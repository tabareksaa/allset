#!/bin/sh
set -eu
cd "$(dirname "$0")"
if [ ! -x .venv/bin/python ]; then
  python3 -m venv .venv
fi
requirements_hash=$(shasum -a 256 requirements.txt | cut -d' ' -f1)
installed_hash=$(cat .venv/.requirements-hash 2>/dev/null || true)
if [ "$requirements_hash" != "$installed_hash" ]; then
  .venv/bin/python -m pip install --disable-pip-version-check -r requirements.txt
  printf '%s' "$requirements_hash" > .venv/.requirements-hash
fi
exec .venv/bin/python server.py
