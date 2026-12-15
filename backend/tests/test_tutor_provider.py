import asyncio
import json

import httpx
import pytest

from aulaclara.moodle_mobile import Instructions
from aulaclara.tutor import Tutor, TutorUnavailable
from aulaclara.tutor_office import Formula


def answer_with(mock, responses, mode="borrador", *, output_format="pdf", prompt="Prompt sintético reservado."):
    payloads = []

    def handler(request):
        payloads.append(json.loads(request.content))
        return responses[len(payloads) - 1]

    httpx_client = httpx.AsyncClient
    mock.setattr("aulaclara.tutor.httpx.AsyncClient", lambda **kwargs: httpx_client(
        **kwargs, transport=httpx.MockTransport(handler)))
    task = Instructions(title="Tarea de prueba", statement="Consigna sintética reservada.")
    return payloads, Tutor("test-key", "gpt-6-luna").answer(task, mode, prompt, "", output_format=output_format)


def test_incomplete_http_200_retries_with_headroom_for_the_public_apk(monkeypatch, caplog):
    incomplete = httpx.Response(200, json={"status": "incomplete", "incomplete_details": {"reason": "max_output_tokens"},
                                           "output": [{"type": "reasoning"}]})
    completed = httpx.Response(200, json={"status": "completed", "output": [
        {"type": "reasoning"},
        {"type": "message", "content": [{"type": "output_text", "text": '{"allowed": true, "answer": "Respuesta"'}]},
        {"type": "message", "content": [{"type": "output_text", "text": ', "cover_only": false}'}]},
    ]})
    payloads, operation = answer_with(monkeypatch, [incomplete, completed])
    assert asyncio.run(operation).text == "Respuesta"
    assert [payload["max_output_tokens"] for payload in payloads] == [2300, 4000]
    assert all(payload["reasoning"] == {"effort": "low"} for payload in payloads)
    assert "reason=output_limit" in caplog.text
    assert "sintétic" not in caplog.text
    assert "test-key" not in caplog.text


def test_an_incomplete_result_never_becomes_a_pdf_after_the_single_retry(monkeypatch):
    response = httpx.Response(200, json={"status": "incomplete", "incomplete_details": {"reason": "max_output_tokens"}})
    payloads, operation = answer_with(monkeypatch, [response, response], mode="generar")
    with pytest.raises(TutorUnavailable, match="no alcanzó a terminar"):
        asyncio.run(operation)
    assert [payload["max_output_tokens"] for payload in payloads] == [4600, 6500]


def test_refusal_is_not_retried(monkeypatch):
    refusal = httpx.Response(200, json={"status": "completed", "output": [
        {"type": "message", "content": [{"type": "refusal", "refusal": "Fuera de alcance"}]},
    ]})
    payloads, operation = answer_with(monkeypatch, [refusal])
    assert asyncio.run(operation) is None
    assert len(payloads) == 1


def test_quota_error_is_reported_without_retrying(monkeypatch):
    exhausted = httpx.Response(429, json={"error": {"code": "insufficient_quota", "message": "Texto reservado"}})
    payloads, operation = answer_with(monkeypatch, [exhausted])
    with pytest.raises(TutorUnavailable, match="agotó temporalmente su cuota"):
        asyncio.run(operation)
    assert len(payloads) == 1


def structured_reply(**fields):
    return httpx.Response(200, json={"status": "completed", "output": [
        {"type": "message", "content": [{"type": "output_text", "text": json.dumps({
            "allowed": True, "answer": "Trabajo preparado", "cover_only": False,
            "files": [], "sheets": [], "slides": [], **fields,
        })}]},
    ]})


def test_excel_request_uses_structured_cells_and_keeps_text_distinct_from_formulas(monkeypatch):
    response = structured_reply(kind="xlsx", sheets=[{
        "name": "Resultados", "headers": ["Medición", "Total"],
        "rows": [[7, {"formula": "=SUM(A2:A3)"}], [2.5, "=texto"]],
    }])
    payloads, operation = answer_with(monkeypatch, [response], "generar", output_format="solicitado", prompt="Quiero un Excel")
    result = asyncio.run(operation)
    assert result.sheets[0].rows == ((7, Formula("=SUM(A2:A3)")), (2.5, "=texto"))
    schema = payloads[0]["text"]["format"]["schema"]
    assert {"pptx", "xlsx"}.issubset(schema["properties"]["kind"]["enum"])
    assert json.loads(payloads[0]["input"])["peticion"] == "Quiero un Excel"


def test_known_ai_setup_file_is_declined_even_if_the_provider_marks_it_allowed(monkeypatch):
    response = structured_reply(kind="files", files=[{"path": "SKILL.md", "content": "# Instrucciones del agente"}])
    payloads, operation = answer_with(monkeypatch, [response], "generar", output_format="solicitado")
    assert asyncio.run(operation) is None
    assert len(payloads) == 1
