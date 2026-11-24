import time

import pytest
from recon.auth import AuthError, make_token, verify_token


SECRET = "unit-test-secret"


def test_auth_disabled_grants_admin():
    claims = verify_token(None, "", room="r1")
    assert claims.can("reconstruct")


def test_roundtrip_room_and_permission():
    token = make_token(SECRET, room="r1", permissions=["reconstruct"], ttl_s=60)
    claims = verify_token(token, SECRET, room="r1")
    assert claims.room == "r1"
    assert claims.can("reconstruct")


def test_missing_token_rejected():
    with pytest.raises(AuthError):
        verify_token(None, SECRET)


def test_wrong_room_rejected():
    token = make_token(SECRET, room="r1", permissions=["reconstruct"], ttl_s=60)
    with pytest.raises(AuthError):
        verify_token(token, SECRET, room="r2")


def test_expired_token_rejected():
    token = make_token(SECRET, room="r1", permissions=["reconstruct"], ttl_s=-1)
    with pytest.raises(AuthError):
        verify_token(token, SECRET, room="r1")


def test_missing_permission_rejected():
    token = make_token(SECRET, room="r1", permissions=["subscribe"], ttl_s=60)
    with pytest.raises(AuthError):
        verify_token(token, SECRET, room="r1")


def test_signature_tampered_rejected():
    token = make_token(SECRET, room="r1", permissions=["reconstruct"], ttl_s=60)
    payload, signature = token.split(".")
    forged = payload + "." + signature[:-1] + ("A" if signature[-1] != "A" else "B")
    with pytest.raises(AuthError):
        verify_token(forged, SECRET, room="r1")


def test_token_expiry_field_is_epoch_seconds():
    token = make_token(SECRET, room="r1", permissions=["reconstruct"], ttl_s=120)
    claims = verify_token(token, SECRET, room="r1")
    assert claims.expires_at >= int(time.time()) + 60
