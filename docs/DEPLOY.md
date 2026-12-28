# Deploying the API (free tier)

The API is one container (`services/api/Dockerfile`, ~520 MB, full 成语 lexicon baked in). It is stateless: state lives in Postgres, blobs, and an optional Redis.

## Option A: Google Cloud Run (recommended)
```bash
gcloud run deploy monet --source services/api --region europe-west1 \
  --allow-unauthenticated --memory 1Gi --max-instances 2 --min-instances 0 \
  --set-env-vars MONET_ENV=prod,MONET_AUTH_MODE=supabase,MONET_LLM_PROVIDER=gemini \
  --set-secrets MONET_LLM_API_KEY=gemini-key:latest,MONET_SUPABASE_JWT_SECRET=supabase-jwt:latest,MONET_DATABASE_URL=db-url:latest
```
`--allow-unauthenticated` only opens the network door: every `/v1/*` route except `/v1/health` still requires a valid Supabase JWT.

Cold start is ~3 s (lexicon + jieba). Keep `--max-instances` low: the free LLM tier is the real limit.

## Postgres: Supabase
Create a project, copy the **session pooler** connection string and set it as `MONET_DATABASE_URL` using the `postgresql+asyncpg://` scheme. Migrations run automatically at start (`alembic upgrade head`). Enable pgvector only when a feature needs it.

## Auth: Supabase JWT
`MONET_AUTH_MODE=supabase` + `MONET_SUPABASE_JWT_SECRET` (Project settings → API → JWT secret). The Android app signs users in with Supabase Auth and sends the access token as `Authorization: Bearer …`.

## Blobs
`MONET_BLOB_DIR` is a local disk path (`/data/blobs`), which Cloud Run wipes between instances. Before production, add a Supabase Storage `BlobStore` (interface in `documents/store.py`) or mount a volume.

## LLM
Gemini free tier. A fallback chain (`MONET_LLM_FALLBACK_MODELS`) absorbs 429s; when every model is exhausted the API degrades to dictionary results with an empty `translation`. For more capacity, point `openai_compat` at Groq, DeepSeek or Qwen.

### Second LLM provider
A Gemini-wide outage (503 on every model, or the shared free-key quota) takes the whole chain down. Add a second vendor with an OpenAI-compatible API (Groq, DeepSeek, Qwen) as a fallback; it is configuration only.

1. Create an API key at the vendor and store it as a secret:
   ```bash
   printf '%s' 'THE_KEY' | gcloud secrets create llm-compat-key --data-file=- --project monet-515122
   ```
   (the Cloud Run service account needs `roles/secretmanager.secretAccessor` on it).
2. Deploy with `--update-*` flags, which keep the other env vars (do not use `--set-env-vars`, it replaces them all). The `^@^` prefix changes the separator so the JSON commas survive:
   ```bash
   gcloud run services update monet --project monet-515122 --region europe-west1 \
     --update-secrets MONET_LLM_COMPAT_API_KEY=llm-compat-key:latest \
     --update-env-vars '^@^MONET_LLM_COMPAT_BASE_URL=https://api.deepseek.com/v1@MONET_LLM_FALLBACK_MODELS=["gemini-3.8-flash","openai_compat:deepseek-chat"]@MONET_LLM_FAST_MODELS=["gemini-3.1-flash-lite","openai_compat:deepseek-chat"]'
   ```
3. Entries are `model` (the primary `MONET_LLM_PROVIDER`) or `<provider>:<model>` with provider `gemini` or `openai_compat`. Optional `MONET_LLM_COMPAT_JSON_MODE=false` for vendors that reject `response_format`. If the key or base URL is missing, the prefixed entries are skipped with one startup warning. Each `provider/model` has its own cool-down, so Gemini entries can cool down while the compat entry keeps serving.

## Streamed screen (`POST /v1/annotate/lines/stream`)
One model call translates a whole screen and each line is sent as soon as it is complete (NDJSON). Any proxy in front must not buffer: the response sets `X-Accel-Buffering: no`, and compression must stay off for `application/x-ndjson`.

| Setting (`MONET_` prefix) | Default | Meaning |
|---|---|---|
| `LLM_STREAM_FIRST_LINE_S` | 1.2 | no line by then: a second attempt (same model if it is the first fast model or answered recently, else the next) |
| `LLM_STREAM_STALL_S` | 2.0 | silent this long after that: one more attempt, for the missing lines only |
| `LLM_STREAM_MAX_CALLS` | 4 | model calls per request, including failovers after 429 / 5xx |
| `LLM_STREAM_GLOSS_S` | 12 | word meanings and expression explanations (`glosses: true`): this long after the last translation, then they are given up |
| `LLM_DEADLINE_FAST_S` | 10 | whole request; lines still missing come with an empty translation |
| `LLM_MAX_OUTPUT_TOKENS_STREAM` | 8192 | output cap of one streamed call |

Lines a clean answer left out are asked for once more. After an error with no other healthy model left, the same one is asked again for the missing lines (not after a 429). Cache reads and writes are bounded, so a slow Redis costs a miss rather than a hung request.

Its expressions come from the dictionaries only. Metrics: `monet_lines_stream_first_line_seconds`, `monet_lines_stream_last_line_seconds`.

## Local smoke test of the image
```bash
docker build -t monet-api services/api
docker run --rm -p 8080:8080 -e MONET_ENV=dev -e MONET_AUTH_MODE=dev -e MONET_LLM_PROVIDER=fake monet-api
```
