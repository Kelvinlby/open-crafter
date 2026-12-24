"""``python -m opencrafter``: unified CLI (defaults to listing running games)."""

from __future__ import annotations

from .cli import main

if __name__ == "__main__":
    raise SystemExit(main(prog="python -m opencrafter", default_to_games=True))
