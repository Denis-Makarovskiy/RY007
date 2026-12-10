"""ADR-014: защита от сброса через вход Google. Google подменён: свой ключ RSA подписывает id_token, JWKS отдаёт его публичную часть."""
from __future__ import annotations

import base64
import json
import secrets
import time
from pathlib import Path
from urllib.parse import parse_qs, urlparse

import pytest
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from fastapi.testclient import TestClient

from conftest import Env, PARENT_TG
from ry007 import families, frp_google, signing
from ry007.app import create_app
from ry007.config import Settings

CLIENT_ID = "test-client.apps.googleusercontent.com"
SUB = "112233445566778899001"
BASE = "https://ry007.example.org"
_KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)


def _b64(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def _jwks() -> dict:
    n = _KEY.public_key().public_numbers()
    return {"keys": [{"kty": "RSA", "kid": "k1", "alg": "RS256", "n": _b64(n.n.to_bytes(256, "big")), "e": _b64(n.e.to_bytes(3, "big"))}]}


def _token(nonce: str, over: dict) -> str:
    now = int(time.time())
    claims = {"iss": "https://accounts.google.com", "aud": CLIENT_ID, "sub": SUB, "email": "Dad.Owner" + "@" + "gmail.com", "email_verified": True,
              "iat": now, "exp": now + 3600, "nonce": nonce, **over}
    head = _b64(json.dumps({"alg": "RS256", "kid": "k1", "typ": "JWT"}).encode())
    body = _b64(json.dumps(claims).encode())
    sig = _KEY.sign(f"{head}.{body}".encode(), padding.PKCS1v15(), hashes.SHA256())
    return f"{head}.{body}.{_b64(sig)}"


@pytest.fixture()
def g(tmp_path: Path, monkeypatch):  # noqa: ANN001, ANN201
    settings = Settings(env="test", db_path=tmp_path / "t.sqlite3", telegram_bot_token=f"1234567:{secrets.token_hex(17)}",
                        signing_key_pem=signing.generate_private_pem().decode(), dev_endpoints=True, enroll_attempts_per_minute=1000,
                        public_url=BASE, google_oauth_client_id=CLIENT_ID, google_oauth_client_secret="s3cr3t")
    app = create_app(settings)
    client = TestClient(app, base_url=BASE)
    client.__enter__()
    with app.state.ctx.db.transaction() as con:
        ids = families.create_family(con, name="Семья", timezone="UTC", parent_telegram_user_id=PARENT_TG,
                                     parent_display_name="Папа", teen_display_name="Подросток")
    env = Env(client, settings, app.state.ctx.signer, ids)
    state: dict = {"posts": [], "token_over": {}}

    def post(url: str, data: dict) -> dict:
        state["posts"].append(data)
        nonce = state["nonce"]
        return {"id_token": _token(nonce, state["token_over"]), "access_token": "x"}

    monkeypatch.setattr(frp_google, "_http_post_form", post)
    monkeypatch.setattr(frp_google, "_http_get_json", lambda url: _jwks())
    frp_google.reset_cache()
    yield env, state, app
    client.__exit__(None, None, None)


def _link(env: Env) -> str:
    r = env.client.post("/v1/parent/family/frp-google-link", headers=env.parent_headers(key=None))
    assert r.status_code == 200, r.text
    return r.json()["url"]


def _start(env: Env, state: dict, url: str):  # noqa: ANN202
    r = env.client.get(url, follow_redirects=False)
    assert r.status_code == 302, r.text
    q = parse_qs(urlparse(r.headers["location"]).query)
    assert urlparse(r.headers["location"]).netloc == "accounts.google.com"
    assert q["client_id"] == [CLIENT_ID] and q["redirect_uri"] == [BASE + "/v1/public/frp/google/callback"]
    assert q["code_challenge_method"] == ["S256"] and q["scope"] == ["openid email"]
    state["nonce"] = q["nonce"][0]
    return q


def _protection(env: Env) -> dict:
    return env.client.get("/v1/parent/family/protection", headers=env.parent_headers(key=None)).json()["frp"]


def test_full_flow_adds_account_and_signed_policy(g) -> None:  # noqa: ANN001
    env, state, _ = g
    assert _protection(env)["google_login"] is True
    q = _start(env, state, _link(env))
    r = env.client.get("/v1/public/frp/google/callback", params={"state": q["state"][0], "code": "abc"})
    assert r.status_code == 200 and "Аккаунт добавлен" in r.text
    # PKCE: verifier, отправленный в Google, соответствует challenge из адреса входа
    assert frp_google.challenge_of(state["posts"][0]["code_verifier"]) == q["code_challenge"][0]
    p = _protection(env)
    assert p["count"] == 1 and p["accounts"] == ["d***@gmail.com"]
    assert SUB not in json.dumps(p)
    dev = env.enroll_device()
    assert env.fetch_policy(dev["device_token"])["device"]["frp_accounts"] == [SUB]
    # повтор той же ссылки не работает
    r2 = env.client.get("/v1/public/frp/google/callback", params={"state": q["state"][0], "code": "abc"})
    assert r2.status_code == 400 and "не действует" in r2.text
    # повторный вход тем же аккаунтом — «уже в списке», без дубля
    q = _start(env, state, _link(env))
    r3 = env.client.get("/v1/public/frp/google/callback", params={"state": q["state"][0], "code": "abc"})
    assert "уже в списке" in r3.text and _protection(env)["count"] == 1


def test_secret_and_email_not_in_audit(g) -> None:  # noqa: ANN001
    env, state, app = g
    q = _start(env, state, _link(env))
    env.client.get("/v1/public/frp/google/callback", params={"state": q["state"][0], "code": "abc"})
    with app.state.ctx.db.read() as con:
        dump = json.dumps([dict(r) for r in con.execute("SELECT * FROM audit_log")], ensure_ascii=False)
        tickets = json.dumps([dict(r) for r in con.execute("SELECT * FROM frp_google_ticket")])
    assert SUB not in dump and "gmail" not in dump.lower() and "s3cr3t" not in dump
    assert q["state"][0] not in tickets   # в БД только хеш билета


def test_other_browser_cannot_finish(g) -> None:  # noqa: ANN001
    env, state, app = g
    q = _start(env, state, _link(env))
    other = TestClient(app, base_url=BASE)
    r = other.get("/v1/public/frp/google/callback", params={"state": q["state"][0], "code": "abc"})
    assert r.status_code == 400 and not state["posts"]
    # и не сжёг билет: родной браузер завершает
    r = env.client.get("/v1/public/frp/google/callback", params={"state": q["state"][0], "code": "abc"})
    assert "Аккаунт добавлен" in r.text


@pytest.mark.parametrize("over, reason", [
    ({"aud": "other-client"}, "bad_aud"), ({"iss": "https://evil.example"}, "bad_iss"), ({"email_verified": False}, "email_not_verified"),
    ({"exp": 1}, "expired"), ({"sub": "not-a-number"}, "bad_sub"), ({"nonce": "wrong"}, "bad_nonce"),
])
def test_bad_token_rejected(g, over, reason) -> None:  # noqa: ANN001
    env, state, app = g
    state["token_over"] = over
    q = _start(env, state, _link(env))
    r = env.client.get("/v1/public/frp/google/callback", params={"state": q["state"][0], "code": "abc"})
    assert r.status_code == 400 and "не добавлен" in r.text
    assert _protection(env)["count"] == 0
    with app.state.ctx.db.read() as con:
        row = con.execute("SELECT details_json FROM audit_log WHERE action='family.frp_google_failed'").fetchone()
    assert reason in row[0]


def test_forged_signature_rejected(g, monkeypatch) -> None:  # noqa: ANN001
    env, state, _ = g
    other = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    n = other.public_key().public_numbers()
    monkeypatch.setattr(frp_google, "_http_get_json", lambda url: {"keys": [{"kty": "RSA", "kid": "k1", "n": _b64(n.n.to_bytes(256, "big")),
                                                                          "e": _b64(n.e.to_bytes(3, "big"))}]})
    frp_google.reset_cache()
    q = _start(env, state, _link(env))
    r = env.client.get("/v1/public/frp/google/callback", params={"state": q["state"][0], "code": "abc"})
    assert r.status_code == 400 and _protection(env)["count"] == 0


def test_alg_none_rejected() -> None:
    head = _b64(json.dumps({"alg": "none", "kid": "k1"}).encode())
    with pytest.raises(frp_google.GoogleError) as e:
        frp_google.verify_id_token(f"{head}.{_b64(b'{}')}.", client_id=CLIENT_ID, nonce="n")
    assert e.value.code == "bad_alg"


def test_user_denied(g) -> None:  # noqa: ANN001
    env, state, _ = g
    q = _start(env, state, _link(env))
    r = env.client.get("/v1/public/frp/google/callback", params={"state": q["state"][0], "error": "access_denied"})
    assert r.status_code == 400 and not state["posts"]


def test_bad_ticket_and_disabled(g, tmp_path: Path) -> None:  # noqa: ANN001
    env, _, _ = g
    assert env.client.get("/v1/public/frp/google/start", params={"ticket": "nope"}).status_code == 400
    s = Settings(env="test", db_path=tmp_path / "x.sqlite3", telegram_bot_token=f"1234567:{secrets.token_hex(17)}",
                 signing_key_pem=signing.generate_private_pem().decode(), public_url=BASE)
    app = create_app(s)
    with TestClient(app, base_url=BASE) as c:
        assert c.get("/v1/public/frp/google/start", params={"ticket": "x"}).status_code == 503
        with app.state.ctx.db.transaction() as con:
            ids = families.create_family(con, name="С", timezone="UTC", parent_telegram_user_id=PARENT_TG, parent_display_name="П",
                                         teen_display_name="Т")
        e = Env(c, s, app.state.ctx.signer, ids)
        r = c.post("/v1/parent/family/frp-google-link", headers=e.parent_headers(key=None))
        assert r.status_code == 503
        assert c.get("/v1/parent/family/protection", headers=e.parent_headers(key=None)).json()["frp"]["google_login"] is False


def test_ticket_rate_limit(g) -> None:  # noqa: ANN001
    env, _, _ = g
    for _ in range(frp_google.TICKETS_PER_HOUR):
        _link(env)
    r = env.client.post("/v1/parent/family/frp-google-link", headers=env.parent_headers(key=None))
    assert r.status_code == 429


def test_settings_repr_hides_secret() -> None:
    assert "s3cr3t" not in repr(Settings(google_oauth_client_secret="s3cr3t"))
