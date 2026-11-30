"""RFC 6238 one-time codes (SHA-1, 6 digits, 30 seconds): what an authenticator app shows for identity's admin second
factor (services/identity AdminTotp). The suite enrolls a fresh admin and answers with these codes."""
import base64
import hashlib
import hmac
import struct
import time


def totp(base32_secret, at=None, step=30, digits=6):
    secret = base32_secret.strip().replace(" ", "").upper()
    key = base64.b32decode(secret + "=" * (-len(secret) % 8))
    counter = int((time.time() if at is None else at) // step)
    digest = hmac.new(key, struct.pack(">Q", counter), hashlib.sha1).digest()
    offset = digest[-1] & 0x0F
    number = (struct.unpack(">I", digest[offset:offset + 4])[0] & 0x7FFFFFFF) % (10 ** digits)
    return str(number).zfill(digits)
