# B-Notes

Use the [Android app and Mac glasses companion](mobile-app/README.md) to record and summarize meetings on the phone. The phone works offline and needs no web server.

## Web demo

Open [B-Notes](http://127.0.0.1:5173/) and choose a sample meeting, or paste a transcript and select **Create notes**. **Cautious** lets you review a draft before saving. Use **New meeting** to start a separate session.

Samples run locally. For typed transcripts, the web demo can use a provider configured in `app/.env`. Select **Simulate offline** before submitting to keep processing local. Browser dictation may use an online speech service.

To restart the API from the project root, run the following in one terminal.

```sh
cd app
.venv/bin/uvicorn backend.main:app --host 127.0.0.1 --port 8000 --reload
```

Start the web interface in another terminal.

```sh
cd app/frontend
npm run dev -- --host 127.0.0.1 --port 5173 --strictPort
```

For a fresh setup, use Python 3.12 or later to create `app/.venv`. Install the web project with `.venv/bin/python -m pip install -e .` from `app/` and run `npm ci` in `app/frontend/`. API keys are optional.

## Checks

From `app/`, run `.venv/bin/python -m pytest -q` and `.venv/bin/python -m evals.run_eval`. From `app/frontend/`, run `npm run build`. The [native setup guide](mobile-app/README.md#verify-and-reproduce) covers the Android and Mac checks.
