---
paths:
  - "llm/**"
  - "bin/llm"
  - "bin/llm.cmd"
  - "config/llm.conf"
  - "scripts/17-llm.sh"
  - "scripts/lib/llm-db.sh"
---

# Testing the LLM helper (F-017)

- Test without root with your own `ollama serve` on another port (`/dev/nvidia*` is 0666) and the helper with
  `OLLAMA_URL`/`LLM_PORT`/`LLM_DSN` (router: `ROUTER_DSN`).
- The logs are in PostgreSQL. `tests/llm_box.py` gives the tests a throwaway server with the real roles and tables; never
  point a test at the box's own database.
