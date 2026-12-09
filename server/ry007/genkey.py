"""`python -m ry007.genkey путь/к/policy.pem` — создаёт приватный ключ подписи (права 0600), печатает key_id и публичный ключ."""
from __future__ import annotations

import os
import sys

from . import signing


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("использование: python -m ry007.genkey путь/к/файлу.pem", file=sys.stderr)
        return 2
    pem = signing.generate_private_pem()
    fd = os.open(argv[1], os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(pem)
    signer = signing.signer_from_pem(pem)
    print(f"key_id: {signer.key_id}\npublic_key: {signing.b64u_encode(signer.public_raw)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
