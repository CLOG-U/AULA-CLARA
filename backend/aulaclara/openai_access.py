from http.client import HTTPSConnection, HTTPException
from urllib.parse import quote

DEFAULT_MODEL = "gpt-6-luna"


def check_model_access(key: str, model: str) -> str:
    if not key:
        return "missing_key"

    connection = HTTPSConnection("api.openai.com", timeout=6)
    try:
        connection.request(
            "GET",
            f"/v1/models/{quote(model, safe='')}",
            headers={"Authorization": f"Bearer {key}", "Accept": "application/json"},
        )
        status = connection.getresponse().status
    except (OSError, HTTPException, ValueError):
        return "provider_unreachable"
    finally:
        connection.close()

    return {
        200: "available",
        401: "invalid_key",
        403: "access_denied",
        404: "model_unavailable",
        429: "rate_limited",
    }.get(status, "provider_error")
