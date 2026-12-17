from base64 import b64decode
from html import escape

from fastapi.testclient import TestClient
import pytest

from aulaclara.moodle import MoodleError
from aulaclara.moodle_quiz import QuizPage, read_question
from aulaclara.quiz_media import question_image
from emulator_fixture import FixtureMoodleMobile, SITE, fixture_app
from test_institutional import finish_login, launch_login


QUIZ = "/v2/moodle/courses/7/quizzes/1"


def page_body(page, **values):
    return {"page": page["page"], "revision": page["revision"], **values}


def test_quiz_suggestions_edits_submission_and_published_grade(tmp_path):
    mobile = FixtureMoodleMobile(SITE)
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        snapshot = client.get("/v2/moodle/snapshot", headers=headers).json()
        quiz = next(q for q in snapshot["quizzes"] if q["course_id"] == 7)
        assert quiz["title"] == "Cuestionario del agua" and quiz["status"] == "pending"
        assert not mobile.quiz_attempts
        start = client.post(QUIZ + "/start", headers=headers).json()
        attempt, page = start["attempt_id"], start["page"]
        route = f"{QUIZ}/attempts/{attempt}"
        assert client.get("/v2/moodle/snapshot", headers=headers).json()["quizzes"][0]["status"] == "inprogress"
        assert [o["text"] for o in page["questions"][0]["options"]] == ["Precipitación", "Evaporación"]
        suggested = client.post(route + "/suggestions", json=page_body(page), headers=headers).json()
        assert suggested["suggestions"][0]["values"] == ["1"]
        token = headers["X-Moodle-Token"]
        assert not mobile.quiz_attempts[token]["answers"]
        assert client.get("/v2/tutor/1", headers=headers).json()["remaining"] == 2
        assert not client.get("/v2/tutor/1", headers=headers).json()["used"]  # Quiz 1 and assignment 1 are separate.
        invalid = client.post(route + "/responses", json=page_body(page, action="next", answers={"1": ["hidden"]}), headers=headers)
        assert invalid.status_code == 422
        next_page = client.post(route + "/responses", json=page_body(page, action="next", answers={"1": ["0"]}), headers=headers)
        assert next_page.status_code == 200, next_page.text
        assert mobile.quiz_attempts[token]["answers"]["q20:1_answer"] == "0"
        page_two = next_page.json()["page"]
        assert page_two["page"] == 1 and page_two["questions"][0]["kind"] == "text"
        assert client.post(QUIZ + "/start", headers=headers).json()["page"]["page"] == 1
        _, another = finish_login(client, launch_login(client, "B"))
        denied = client.post(route + "/responses", json=page_body(page_two, action="finish", answers={"2": ["Condensación"]}), headers=another)
        assert denied.status_code == 404
        mobile.quiz_grade_visible = False
        sent = client.post(route + "/responses", json=page_body(page_two, action="finish", answers={"2": ["Condensación"]}), headers=headers)
        assert sent.status_code == 200, sent.text
        assert sent.json()["overview"]["state"] == "finished" and sent.json()["overview"]["grade"] is None
        assert client.get("/v2/moodle/snapshot", headers=headers).json()["quizzes"][0]["status"] == "submitted"
        assert client.get("/v2/moodle/snapshot", headers=another).json()["quizzes"][0]["status"] == "pending"
        mobile.quiz_grade_visible = True
        assert client.get(QUIZ, headers=headers).json()["grade"] == {"value": 10, "maximum": 10}


def test_quiz_with_browser_requirements_does_not_start_an_attempt(tmp_path):
    mobile = FixtureMoodleMobile(SITE)
    mobile.quiz_browser_only = True
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        overview = client.get(QUIZ, headers=headers).json()
        assert not overview["can_start"] and overview["moodle_url"].endswith("/mod/quiz/view.php?id=75")
        assert client.post(QUIZ + "/start", headers=headers).status_code == 409
        assert not mobile.quiz_attempts


class ExpandedQuizMobile(FixtureMoodleMobile):
    question_type = "match"
    picture = b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/sRkAAAAASUVORK5CYII=")

    def quiz_request(self, token, function, fields):
        raw = super().quiz_request(token, function, fields)
        if function == "mod_quiz_get_attempt_data" and fields["page"] == 1:
            attempt = self.quiz_attempts[token]
            selectors = []
            for i, label in enumerate(("Vapor a líquido", "Líquido a vapor")):
                field = f"q20:2_sub{i}"
                choices = "".join(f'<option value="{value}" {"selected" if attempt["answers"].get(field, "0") == str(value) else ""}>'
                                  f'{text}</option>' for value, text in enumerate(("Elige", "Condensación", "Evaporación")))
                selectors.append(f'<tr><td id="m{i}">{label}</td><td><select name="{field}" aria-describedby="qt m{i}">'
                                 f'{choices}</select></td></tr>')
            raw["questions"] = [{"slot": 2, "questionnumber": "2", "type": self.question_type, "html": (
                f'<input type="hidden" name="q20:2_:sequencecheck" value="{attempt["sequence"]}">'
                '<div class="qtext" id="qt">Relaciona las fases del agua.'
                '<img alt="Ciclo del agua" src="/pluginfile.php/19/question/questiontext/20/2/ciclo.png"></div>'
                f'<table class="answer">{"".join(selectors)}</table>')}]
        return raw

    async def download(self, token, attachment, *, max_bytes):
        assert token in self.quiz_attempts and max_bytes == 3 * 1024 * 1024
        assert attachment.url == SITE + "/webservice/pluginfile.php/19/question/questiontext/20/2/ciclo.png"
        return self.picture


def test_quiz_matching_image_and_browser_refresh_use_the_same_attempt(tmp_path):
    mobile = ExpandedQuizMobile(SITE)
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        start = client.post(QUIZ + "/start?expanded=true", headers=headers).json()
        attempt = start["attempt_id"]
        route = f"{QUIZ}/attempts/{attempt}"
        next_page = client.post(route + "/responses?expanded=true", headers=headers,
                                json=page_body(start["page"], action="next", answers={"1": ["0"]}))
        assert next_page.status_code == 200, next_page.text
        page = next_page.json()["page"]
        assert page["attempt_url"] == f"{SITE}/mod/quiz/attempt.php?attempt={attempt}&page=1&cmid=75"
        question = page["questions"][0]
        assert page["editable"] and question["kind"] == "matching"
        assert question["text"] == "Relaciona las fases del agua. Ciclo del agua"
        assert [field["label"] for field in question["selectors"]] == ["Vapor a líquido", "Líquido a vapor"]
        legacy = client.get(route + "/resume", headers=headers).json()["page"]
        assert not legacy["editable"] and legacy["questions"][0]["text"] == question["text"]
        image_url = route + "/pages/1/images/" + question["images"][0]["id"]
        assert client.get(image_url).status_code == 401
        _, another = finish_login(client, launch_login(client, "B"))
        assert client.get(image_url, headers=another).status_code == 404
        assert client.get(route + "/resume?expanded=true", headers=another).status_code == 404
        image = client.get(image_url, headers=headers)
        assert image.content == mobile.picture and image.headers["Content-Type"] == "image/png"
        assert client.get(route + "/pages/1/images/" + "0" * 32, headers=headers).status_code == 404
        suggestions = client.post(route + "/suggestions?expanded=true", headers=headers, json=page_body(page))
        assert suggestions.json() == {"suggestions": []}
        assert client.get("/v2/tutor/1", headers=headers).json()["remaining"] == 3
        save = client.post(route + "/responses?expanded=true", headers=headers,
                           json=page_body(page, action="save", answers={"2": ["1", "0"]}))
        assert save.status_code == 200, save.text
        resumed = client.get(route + "/resume?expanded=true", headers=headers).json()
        assert resumed["attempt_id"] == attempt
        assert resumed["page"]["questions"][0]["values"] == ["1", "0"]
        mobile.question_type = "ordering"
        fallback = client.get(route + "/resume?expanded=true", headers=headers).json()["page"]
        assert not fallback["editable"] and fallback["questions"][0]["text"] == question["text"]
        assert fallback["attempt_url"] == page["attempt_url"]
        mobile.quiz_attempts[headers["X-Moodle-Token"]]["state"] = "finished"
        assert client.get(route + "/resume?expanded=true", headers=headers).status_code == 409
        assert client.get(QUIZ, headers=headers).json()["state"] == "finished"
        assert len(mobile.quiz_attempts) == 1


def test_quiz_can_skip_pages_and_save_only_answered_rows(tmp_path):
    mobile = FixtureMoodleMobile(SITE)
    mobile.quiz_matching_page = True
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        start = client.post(QUIZ + "/start?expanded=true", headers=headers).json()
        attempt = mobile.quiz_attempts[headers["X-Moodle-Token"]]
        route = f"{QUIZ}/attempts/{start['attempt_id']}/responses?expanded=true"

        def edit(page, action, **values):
            return client.post(route, headers=headers, json=page_body(page, action=action, **values))

        second = edit(start["page"], "next").json()["page"]
        assert second["page"] == 1 and not second["sequential"]
        assert attempt["sequence"] == 1 and not attempt["answers"]
        assert [q["kind"] for q in second["questions"]] == ["matching", "external"]
        question = second["questions"][0]
        assert [field["label"] for field in question["selectors"]] == ["Lluvia", "Vapor", "Nubes", "Escorrentía", "Infiltración", "Acumulación"]
        assert question["values"] == [""] * 6
        assert edit(second, "next", answers={"4": ["0"]}).status_code == 422
        picked = ["0", "", "2", "", "", ""]
        third = edit(second, "next", answers={"2": picked}).json()["page"]
        assert third["page"] == 2
        assert attempt["answers"]["q20:2_sub0"] == "1" and attempt["answers"]["q20:2_sub1"] == "0"
        second = edit(third, "previous").json()["page"]
        assert second["questions"][0]["values"] == picked
        again = edit(second, "next").json()["page"]
        assert again["page"] == 2
        assert attempt["sequence"] == 2
        finished = edit(again, "finish").json()["overview"]
        assert finished["state"] == "finished" and attempt["answers"]["q20:2_sub2"] == "3"
        assert "q20:3_answer" not in attempt["answers"]


def test_sequential_quiz_can_advance_blank_but_cannot_reopen_the_prior_page(tmp_path):
    mobile = FixtureMoodleMobile(SITE)
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        start = client.post(QUIZ + "/start?expanded=true", headers=headers).json()
        route = f"{QUIZ}/attempts/{start['attempt_id']}/responses?expanded=true"
        page = start["page"]
        assert page["sequential"]
        advanced = client.post(route, headers=headers, json=page_body(page, action="next"))
        assert advanced.status_code == 200, advanced.text
        second = advanced.json()["page"]
        assert second["page"] == 1 and second["previous_page"] is None
        assert client.post(route, headers=headers, json=page_body(second, action="previous")).status_code == 422
        assert client.post(route, headers=headers, json=page_body(page, action="save", answers={"1": ["1"]})).status_code == 409
        assert not mobile.quiz_attempts[headers["X-Moodle-Token"]]["answers"]


def test_moodle_match_variant_uses_the_question_counter_and_only_matching_controls():
    markup = ('<div class="qtext">Relaciona los elementos.</div><table class="answer">'
              '<tr><th>Primer elemento</th><td><select name="q20:2_sub0">'
              '<option value="0" disabled>Elegir</option><option value="4" selected>A</option></select></td></tr></table>'
              '<select name="navigation"><option value="1">Página anterior</option></select>')
    raw = {"slot": 2, "type": "randomsamatch", "sequencecheck": 7, "blockedbyprevious": "0", "html": markup}
    question = read_question(raw, SITE, True)
    assert question.kind == "matching" and question.selectors[0].label == "Primer elemento"
    assert question.current == ("0",)
    assert question.response([""]) == {"q20:2_:sequencecheck": "7", "q20:2_sub0": "0"}
    assert read_question({**raw, "blockedbyprevious": True}, SITE, True).kind == "blocked"
    assert read_question({**raw, "type": "ordering"}, SITE, True).kind == "external"
    assert read_question({**raw, "html": markup.replace('<select name="q20:2_sub0"', '<select disabled name="q20:2_sub0"')}, SITE, True).kind == "external"


def test_essay_preserves_saved_html_and_encodes_new_text():
    previous = "<p>Mi respuesta original</p>"
    markup = ('<div class="qtext">Explica el ciclo.</div><input type="hidden" name="q20:4_:sequencecheck" value="1">'
              f'<textarea name="q20:4_answer">{escape(previous)}</textarea>'
              '<input type="hidden" name="q20:4_answerformat" value="1">')
    raw = {"slot": 4, "type": "essay", "html": markup}
    question = read_question(raw, SITE, True)
    assert question.kind == "essay" and question.current == ("Mi respuesta original",)
    assert question.response(list(question.current))["q20:4_answer"] == previous
    text = "Parte A < B\nSegunda línea"
    wire = question.response([text])
    assert wire["q20:4_answer"] == "Parte A &lt; B<br>Segunda línea" and wire["q20:4_answerformat"] == "1"
    refreshed = read_question({**raw, "html": markup.replace(escape(previous), escape(wire["q20:4_answer"]))}, SITE, True)
    assert QuizPage(3, None, 2, (refreshed,)).saved({4: [text]})
    assert read_question({**raw, "html": markup + '<input name="q20:4_attachments">'}, SITE, True).kind == "external"


def test_question_images_accept_only_safe_moodle_question_file_paths():
    path = "/19/question/answer/20/2/ciclo.png"
    image = question_image(SITE, SITE + "/webservice/pluginfile.php" + path + "?token=not-retained", "Figura")
    assert image.url == SITE + "/webservice/pluginfile.php" + path
    assert "url" not in image.public()
    assert question_image(SITE, "https://other.example/pluginfile.php" + path, "") is None
    assert question_image(SITE, "/pluginfile.php" + path.replace("question/answer", "mod_assign/intro"), "") is None
    assert question_image(SITE, "/pluginfile.php" + path.replace("ciclo.png", "%2e%2e/ciclo.png"), "") is None


def test_gapselect_and_numerical_unit_keep_the_order_of_moodle_fields():
    hidden = '<input type="hidden" name="q20:4_:sequencecheck" value="1">'
    options = '<option value="">Elige</option><option value="1">Una</option><option value="2" selected>Dos</option>'
    gap = read_question({"slot": 4, "type": "gapselect", "html": hidden + (
        f'<div class="qtext">Hay <select name="q20:4_p1">{options}</select> fases.</div>')}, SITE, True)
    assert gap.kind == "matching" and "[Respuesta 1]" in gap.text
    assert gap.response(["1"])["q20:4_p1"] == "2"
    numeric = read_question({"slot": 4, "type": "numerical", "html": hidden + (
        '<div class="qtext">¿Cuál es el volumen?</div><input type="text" name="q20:4_answer" value="8">'
        f'<select name="q20:4_unit">{options}</select>')}, SITE, True)
    assert numeric.kind == "numeric_unit" and numeric.current == ("8", "1")
    assert numeric.response(["8", "1"]) == {"q20:4_:sequencecheck": "1", "q20:4_answer": "8", "q20:4_unit": "2"}
    page = QuizPage(3, None, 2, (numeric,))
    assert not page.saved({4: ["1", "8"]})


def test_cloze_preserves_the_position_of_text_fields_and_selectors():
    markup = ('<div class="formulation"><h4 class="accesshide">Texto de la pregunta</h4>'
              '<p>El resultado fue <span class="subquestion"><label class="subq accesshide">Respuesta Pregunta 16</label>'
              '<input type="text" name="q20:16_sub2_answer" value="correcto"></span> y queda '
              '<select name="q20:16_sub1_answer"><option value="">Elige</option><option value="0" selected>Listo</option>'
              '<option value="9">En espera</option></select>.</p></div>')
    raw = {"slot": 16, "type": "multianswer", "sequencecheck": 6, "html": markup}
    question = read_question(raw, SITE, True, inline_blanks=True)
    assert question.kind == "fill_blanks"
    assert question.fragments == ("El resultado fue", "y queda", ".")
    assert question.text == "El resultado fue [Espacio 1] y queda [Espacio 2] ."
    assert question.current == ("correcto", "0")
    assert question.response(["válido", "1"]) == {
        "q20:16_:sequencecheck": "6", "q20:16_sub2_answer": "válido", "q20:16_sub1_answer": "9",
    }
    assert not QuizPage(15, None, 14, (question,)).saved({16: ["0", "correcto"]})
    with pytest.raises(MoodleError):
        question.response(["válido", "9"])
    assert read_question(raw, SITE, True).kind == "external"
    assert read_question({**raw, "blockedbyprevious": True}, SITE, True, inline_blanks=True).kind == "blocked"
    disabled = markup.replace('<input type="text"', '<input readonly type="text"')
    assert read_question({**raw, "html": disabled}, SITE, True, inline_blanks=True).kind == "external"


def test_short_answer_inside_question_uses_the_original_gap_and_sequence():
    raw = {"slot": 16, "type": "shortanswer", "html": (
        '<input type="hidden" name="q20:16_:sequencecheck" value="6">'
        '<div class="qtext">Completa <input type="text" name="q20:16_answer"> esta frase.</div>')}
    question = read_question(raw, SITE, True, inline_blanks=True)
    assert question.kind == "fill_blanks" and question.fragments == ("Completa", "esta frase.")
    assert question.response(["aquí"])["q20:16_answer"] == "aquí"


def test_cloze_answers_stay_in_the_same_attempt_when_moving_between_pages(tmp_path):
    mobile = FixtureMoodleMobile(SITE)
    mobile.quiz_matching_page = mobile.quiz_cloze_page = True
    options = "?expanded=true&inline_blanks=true"
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        started = client.post(QUIZ + "/start" + options, headers=headers).json()
        attempt = f"{QUIZ}/attempts/{started['attempt_id']}"

        def edit(page, action, **values):
            response = client.post(attempt + "/responses" + options, headers=headers,
                                   json=page_body(page, action=action, **values))
            assert response.status_code == 200, response.text
            return response.json()

        second = edit(started["page"], "next")["page"]
        third = edit(second, "next")["page"]
        assert third["questions"][0]["fragments"] == ["El vapor vuelve al estado", "al perder calor y forma gotas de", "."]
        legacy = client.get(attempt + "/resume?expanded=true", headers=headers).json()
        assert legacy["page"]["questions"][0]["kind"] == "external"
        second = edit(third, "previous", answers={"3": ["líquido", ""]})["page"]
        third = edit(second, "next")["page"]
        assert third["questions"][0]["values"] == ["líquido", ""]
        finished = edit(third, "finish", answers={"3": ["líquido", "agua"]})["overview"]
        assert finished["state"] == "finished"
        attempt_data = mobile.quiz_attempts[headers["X-Moodle-Token"]]
        assert attempt_data["answers"] == {"q20:3_sub2_answer": "líquido", "q20:3_sub1_answer": "agua"}


def test_whole_quiz_draft_requires_confirmation_and_preserves_existing_answers(tmp_path):
    mobile = FixtureMoodleMobile(SITE)
    mobile.quiz_matching_page = mobile.quiz_cloze_page = True
    rendering = "?expanded=true&inline_blanks=true"
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        start = client.post(QUIZ + "/start" + rendering, headers=headers).json()
        route = f"{QUIZ}/attempts/{start['attempt_id']}"
        saved = client.post(route + "/responses" + rendering, headers=headers,
                            json=page_body(start["page"], action="save", answers={"1": ["0"]})).json()["page"]
        index = client.get(route + "/index", headers=headers).json()["questions"]
        assert [(q["slot"], q["page"]) for q in index] == [(1, 0), (2, 1), (4, 1), (3, 2)]
        assert all(q["available"] for q in index)
        jump = client.post(route + "/responses" + rendering, headers=headers,
                           json=page_body(saved, action="jump", target_page=1)).json()["page"]
        partial = client.post(route + "/responses" + rendering, headers=headers,
                              json=page_body(jump, action="save", answers={"2": ["1", "", "", "", "", ""]})).json()["page"]
        jump = client.post(route + "/responses" + rendering, headers=headers,
                           json=page_body(partial, action="jump", target_page=2))
        assert jump.json()["page"]["page"] == 2
        attempt = mobile.quiz_attempts[headers["X-Moodle-Token"]]
        original = attempt["answers"].copy()
        prepared = client.post(route + "/draft", headers=headers)
        assert prepared.status_code == 200, prepared.text
        draft = prepared.json()
        assert [page["page"] for page in draft["pages"]] == [0, 1, 2]
        assert [item["slot"] for item in draft["suggestions"]] == [2, 3]
        assert draft["suggestions"][0]["values"] == ["1", "0", "0", "0", "0", "0"]
        assert attempt["state"] == "inprogress" and attempt["answers"] == original
        assert client.get("/v2/tutor/1", headers=headers).json()["remaining"] == 2

        _, other = finish_login(client, launch_login(client, "B"))
        assert client.post(route + "/draft", headers=other).status_code == 404
        revision = draft["revision"]
        assert client.post(route + "/submit-draft", headers=headers,
                           json={"revision": revision, "answers": {"4": ["0"]}}).status_code == 422
        assert client.post(route + "/submit-draft", headers=headers,
                           json={"revision": "0" * 64, "answers": {"3": ["líquido", "agua"]}}).status_code == 409
        assert attempt["state"] == "inprogress"
        answers = {"2": draft["suggestions"][0]["values"], "3": ["líquido", "agua"]}
        result = client.post(route + "/submit-draft", headers=headers, json={"revision": revision, "answers": answers})
        assert result.status_code == 200, result.text
        assert result.json()["overview"]["state"] == "finished"
        assert attempt["answers"]["q20:1_answer"] == "0"
        assert attempt["answers"]["q20:2_sub0"] == "2"
        assert attempt["answers"]["q20:3_sub2_answer"] == "líquido"


def test_sequential_quiz_index_exposes_number_but_rejects_jump_and_full_draft(tmp_path):
    mobile = FixtureMoodleMobile(SITE)
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        start = client.post(QUIZ + "/start", headers=headers).json()
        route = f"{QUIZ}/attempts/{start['attempt_id']}"
        assert [item["available"] for item in client.get(route + "/index", headers=headers).json()["questions"]] == [True, False]
        assert client.post(route + "/draft", headers=headers).status_code == 409
        assert client.post(route + "/responses", headers=headers,
                           json=page_body(start["page"], action="jump", target_page=1)).status_code == 422
        assert client.get("/v2/tutor/1", headers=headers).json()["remaining"] == 3
