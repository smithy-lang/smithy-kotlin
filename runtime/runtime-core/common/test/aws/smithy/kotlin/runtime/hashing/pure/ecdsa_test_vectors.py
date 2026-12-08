#!/usr/bin/env python3
# Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
# SPDX-License-Identifier: Apache-2.0
"""
Independent source of the P-256 test values in PureEcdsaOptimizedTest.kt and PureEcdsaVectorsTest.kt.

Plain Python big-int ECDSA with RFC 6979 nonces, using only the standard library, so it shares no code with the Kotlin
signer. Run it to check every value in those files:

    python3 ecdsa_test_vectors.py

It exits non-zero on any mismatch. If the `cryptography` package is installed, each signature is also verified with it.
Pass --print to print the values instead, for adding new cases.
"""
import hashlib
import hmac
import os
import re
import sys

P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
A = P - 3
G = (
    0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
    0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5,
)

HERE = os.path.dirname(os.path.abspath(__file__))


def point_add(p1, p2):
    if p1 is None:
        return p2
    if p2 is None:
        return p1
    (x1, y1), (x2, y2) = p1, p2
    if x1 == x2:
        if (y1 + y2) % P == 0:
            return None
        lam = (3 * x1 * x1 + A) * pow(2 * y1, -1, P) % P
    else:
        lam = (y2 - y1) * pow(x2 - x1, -1, P) % P
    x3 = (lam * lam - x1 - x2) % P
    return x3, (lam * (x1 - x3) - y1) % P


def scalar_mult(k, point=G):
    result = None
    while k:
        if k & 1:
            result = point_add(result, point)
        point = point_add(point, point)
        k >>= 1
    return result


def bits2int(b):
    return int.from_bytes(b, "big")  # qlen = hlen = 256, so no shift


def rfc6979_nonces(d, h):
    """Yields RFC 6979 section 3.2 candidates in order, including the K/V update after each one."""
    x = d.to_bytes(32, "big")
    h1 = (bits2int(h) % N).to_bytes(32, "big")
    v = b"\x01" * 32
    k = b"\x00" * 32
    k = hmac.new(k, v + b"\x00" + x + h1, hashlib.sha256).digest()
    v = hmac.new(k, v, hashlib.sha256).digest()
    k = hmac.new(k, v + b"\x01" + x + h1, hashlib.sha256).digest()
    v = hmac.new(k, v, hashlib.sha256).digest()
    while True:
        v = hmac.new(k, v, hashlib.sha256).digest()
        candidate = bits2int(v)
        if 1 <= candidate < N:
            yield candidate
        k = hmac.new(k, v + b"\x00", hashlib.sha256).digest()
        v = hmac.new(k, v, hashlib.sha256).digest()


def sign_with_nonces(d, e, nonces):
    """Signs message scalar e (already reduced mod n); retries the next nonce when r or s is 0."""
    for k in nonces:
        r = scalar_mult(k)[0] % N
        s = pow(k, -1, N) * (e + r * d) % N
        if r and s:
            return r, s
    raise AssertionError("nonces exhausted")


def der(r, s):
    def integer(v):
        b = v.to_bytes((v.bit_length() + 7) // 8 or 1, "big")
        if b[0] & 0x80:
            b = b"\0" + b
        return b"\x02" + bytes([len(b)]) + b

    body = integer(r) + integer(s)
    return b"\x30" + bytes([len(body)]) + body


def sign_message(d, message):
    h = hashlib.sha256(message).digest()
    return der(*sign_with_nonces(d, bits2int(h) % N, rfc6979_nonces(d, h)))


def pattern(size):
    return bytes((i * 31 + 7) & 0xFF for i in range(size))


def verify(d, message, signature):
    try:
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric import ec
    except ImportError:
        return
    ec.derive_private_key(d, ec.SECP256R1()).public_key().verify(signature, message, ec.ECDSA(hashes.SHA256()))


# Inputs that the test files hard-code alongside the values computed here
SIGNATURE_KEYS = [
    0x1,
    0x2,
    N - 1,
    0xDEADBEEF,
    0xF10F781241E2246678B6B45C857069208152A53863E47FAC33F607AB405006F4,  # top bit set
    0x51829A529D91AA39BBEEE65E8D642D4542609EDA1A49E0B72AD355E3D875D31A,
]
SIGNATURE_SIZES = [0, 1, 55, 64, 300, 100_003]

H_AT_LEAST_N_KEY = int.from_bytes(bytes([0x12]) + bytes(30) + bytes([0x01]), "big")
H_AT_LEAST_N_MESSAGE = bytes.fromhex("7f893a8700000000")

RFC6979_KEY = 0xC9AFA9D845BA75166B5C215767B1D6934E50C3DB36E89B127B8A622B120F6721

S_ZERO_D = 0x519B423D715F8B581F4FA8EE59F4771A5B44C8130B4E3EACCA54A56DDA72B464
S_ZERO_K1 = 0x94A1BBB14B906A61A280F245F9E93C7F3B4A6247824F5D33B9670787642A68DE
S_ZERO_K2 = 0x6D3E71882C3B83B156BB14E0AB184AA9FB728068D3AE9FAC421187AE0B2F34C6


def compute():
    values = {}
    for d in SIGNATURE_KEYS:
        for size in SIGNATURE_SIZES:
            signature = sign_message(d, pattern(size))
            verify(d, pattern(size), signature)
            values[f"signature d={d:064x} size={size}"] = signature.hex()

    signature = sign_message(H_AT_LEAST_N_KEY, H_AT_LEAST_N_MESSAGE)
    assert bits2int(hashlib.sha256(H_AT_LEAST_N_MESSAGE).digest()) >= N
    verify(H_AT_LEAST_N_KEY, H_AT_LEAST_N_MESSAGE, signature)
    values["h >= n signature"] = signature.hex()

    nonces = rfc6979_nonces(RFC6979_KEY, hashlib.sha256(b"sample").digest())
    for i in range(3):
        values[f"RFC 6979 nonce {i + 1}"] = f"{next(nonces):064x}"

    # h = -r1 * d mod n makes s = k1^-1 * (h + r1 * d) = 0 for the first nonce
    r1 = scalar_mult(S_ZERO_K1)[0] % N
    h = -r1 * S_ZERO_D % N
    values["s = 0 message scalar"] = f"{h:064x}"
    values["s = 0 retry signature"] = der(*sign_with_nonces(S_ZERO_D, h, [S_ZERO_K1, S_ZERO_K2])).hex()
    return values


def read(name):
    with open(os.path.join(HERE, name)) as f:
        return f.read()


def expected():
    """Pulls the same values out of the Kotlin test files"""
    values = {}
    optimized = read("PureEcdsaOptimizedTest.kt")
    for key, size, signature in re.findall(r'Triple\("([0-9a-f]{64})", ([0-9_]+), "([0-9a-f]+)"\)', optimized):
        values[f"signature d={key} size={int(size.replace('_', ''))}"] = signature

    vectors = read("PureEcdsaVectorsTest.kt")

    def body(test):
        return re.search(rf"fun {test}\(\).*?\n    }}\n", vectors, re.S).group(0)

    values["h >= n signature"] = re.search(r'"(30[0-9a-f]+)"', body("testMessageHashAtLeastN")).group(1)
    for i, nonce in enumerate(re.findall(r'"([0-9a-f]{64})"', body("testRfc6979NonceSequence"))[1:]):
        values[f"RFC 6979 nonce {i + 1}"] = nonce
    retry = body("testRetriesWhenSIsZero")
    values["s = 0 message scalar"] = re.search(r'val h = limbsOf\("([0-9a-f]{64})"\)', retry).group(1)
    values["s = 0 retry signature"] = re.search(r'"(30[0-9a-f]+)"', retry).group(1)
    return values


def main():
    computed = compute()
    if "--print" in sys.argv:
        for name, value in computed.items():
            print(f"{name}: {value}")
        return 0

    found = expected()
    failures = [name for name in computed if found.get(name) != computed[name]]
    failures += [name for name in found if name not in computed]
    for name in failures:
        print(f"MISMATCH {name}\n  test file: {found.get(name)}\n  computed:  {computed.get(name)}")
    print(f"{len(computed) - len(failures)} of {len(computed)} values match")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
