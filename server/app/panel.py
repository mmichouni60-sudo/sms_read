"""Persian browser panel; explicit same-origin session APIs only."""
from pathlib import Path

from fastapi import APIRouter, HTTPException, Request, Response
from fastapi.responses import FileResponse
from pydantic import BaseModel, ConfigDict, Field, SecretStr

from .sms_template_models import ProfileSnapshot, ProfileUpdate
from .sms_templates import load_profile, save_profile
from .bank_catalog import PrivateBankCreate, bank_is_visible, create_private_bank, read_catalog
from .template_preview import PreviewRequest, preview
from .web_auth import COOKIE, SESSION_HOURS, authenticated_web, login_user, require_origin
from .web_passwords import csrf_for, token_digest

router = APIRouter(prefix="/panel", tags=["Web panel"])
ASSETS = Path(__file__).with_name("panel_assets")


class LoginBody(BaseModel):
    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)
    username: str = Field(min_length=1, max_length=64)
    password: SecretStr = Field(min_length=1, max_length=128)


@router.get("", include_in_schema=False)
@router.get("/", include_in_schema=False)
def page():
    return FileResponse(ASSETS / "index.html", media_type="text/html")


@router.get("/assets/panel.css", include_in_schema=False)
def styles():
    return FileResponse(ASSETS / "panel.css", media_type="text/css")


@router.get("/assets/panel.js", include_in_schema=False)
def script():
    return FileResponse(ASSETS / "panel.js", media_type="application/javascript")


@router.post("/api/login")
def login(payload: LoginBody, request: Request, response: Response):
    require_origin(request)
    result = login_user(payload.username, payload.password.get_secret_value())
    if result is None:
        raise HTTPException(401, "Invalid credentials or login temporarily unavailable")
    token, name = result
    response.set_cookie(COOKIE, token, max_age=SESSION_HOURS * 3600, path="/",
                        secure=True, httponly=True, samesite="strict")
    return {"username": name, "csrf_token": csrf_for(token)}


@router.get("/api/session")
def session(request: Request):
    with authenticated_web(request) as (_, _, name, token):
        return {"username": name, "csrf_token": csrf_for(token)}


@router.post("/api/logout")
def logout(request: Request, response: Response):
    with authenticated_web(request, mutate=True) as (cursor, user_id, _, token):
        cursor.execute("DELETE FROM finance.WebSession WHERE TokenHash=? AND UserId=?", token_digest(token), user_id)
    response.delete_cookie(COOKIE, path="/", secure=True, httponly=True, samesite="strict")
    return {"status": "ok"}


@router.get("/api/catalog")
def catalog(request: Request):
    with authenticated_web(request) as (cursor, user_id, _, _):
        return read_catalog(cursor, user_id)


@router.get("/api/profile", response_model=ProfileSnapshot)
def profile(request: Request):
    with authenticated_web(request) as (cursor, user_id, _, _):
        return load_profile(cursor, user_id)


@router.put("/api/profile", response_model=ProfileSnapshot)
def update_profile(payload: ProfileUpdate, request: Request):
    with authenticated_web(request, mutate=True) as (cursor, user_id, _, _):
        return save_profile(cursor, user_id, None, payload)


@router.post("/api/banks", status_code=201)
def add_bank(payload: PrivateBankCreate, request: Request):
    with authenticated_web(request, mutate=True) as (cursor, user_id, _, _):
        return create_private_bank(cursor, user_id, payload)


@router.post("/api/preview")
def preview_template(payload: PreviewRequest, request: Request):
    with authenticated_web(request, mutate=True) as (cursor, user_id, _, _):
        if not bank_is_visible(cursor, user_id, payload.template.bank_code):
            raise HTTPException(422, "Unknown bank")
        return preview(payload)
