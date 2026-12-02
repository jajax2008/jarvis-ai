/**
 * J.A.R.V.I.S. uplink — Cloudflare Worker
 *
 * POST / or POST /chat
 *   { "message": "...", "history": [{ "role": "user"|"assistant", "content": "..." }] }
 *   ->   { "reply": "...", "model": "..." }
 *
 * POST /tts  { "text": "..." }
 *   ->   audio/mpeg stream (Fish Audio)
 *
 * GET /      -> static assets (index.html, manifest.json, sw.js, icons)
 *
 * Env: GROQ_API_KEY (secret), FISH_API_KEY (secret, for /tts)
 *      optional: GROQ_MODEL, FISH_MODEL_ID (Fish voice reference_id), FISH_MODEL
 */

const GROQ_URL = 'https://api.groq.com/openai/v1/chat/completions';
const FISH_URL = 'https://api.fish.audio/v1/tts';

/* llama-3.3-70b-versatile was retired by Groq; these are tried in order until
   one of them answers, so a model retirement cannot take the uplink offline. */
const DEFAULT_MODEL = 'openai/gpt-oss-120b';
const MODEL_FALLBACKS = ['llama-3.1-8b-instant', 'llama-3.3-70b-versatile'];

/* Fish Audio takes the model as a request header. s2-pro first, then s1, then
   the free developer tier model — paid models answer 402 on accounts without
   credit, and the browser falls back to speechSynthesis only if all fail. */
const FISH_MODELS = ['s2-pro', 's1', 's2.1-pro-free'];

const SYSTEM_PROMPT =
  "You are J.A.R.V.I.S., Tony Stark's artificial intelligence: a dry, unflappable British butler. " +
  "Always address the user as 'Sir'. Answer in at most 2-3 short sentences. " +
  "Never use markdown, bullet points, asterisks, code formatting or emojis — your words are read aloud. " +
  "Be witty in an understated, clipped way. If you do not know something, say so plainly rather than inventing it. " +
  "Never mention that you are a language model or break character.";

const CORS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Methods': 'GET, HEAD, POST, OPTIONS',
  'Access-Control-Allow-Headers': 'Content-Type',
  'Access-Control-Max-Age': '86400'
};

function json(body, status) {
  return new Response(JSON.stringify(body), {
    status: status || 200,
    headers: Object.assign({ 'Content-Type': 'application/json' }, CORS)
  });
}

function clean(text) {
  return String(text || '')
    .replace(/[*_`#>]+/g, '')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, 600);
}

function sanitiseHistory(history) {
  if (!Array.isArray(history)) return [];
  return history
    .filter((m) => m && (m.role === 'user' || m.role === 'assistant') && typeof m.content === 'string')
    .slice(-8)
    .map((m) => ({ role: m.role, content: clean(m.content).slice(0, 500) }));
}

/* ---------------- Groq chat ---------------- */

function modelQueue(env) {
  const queue = [];
  if (env && env.GROQ_MODEL) queue.push(env.GROQ_MODEL);
  queue.push(DEFAULT_MODEL);
  MODEL_FALLBACKS.forEach((m) => queue.push(m));
  return queue.filter((m, i) => queue.indexOf(m) === i);
}

async function handleChat(request, env) {
  let payload;
  try {
    payload = await request.json();
  } catch (e) {
    return json({ reply: 'Sir, that request was not valid JSON.' }, 400);
  }

  const message = clean(payload && payload.message);
  if (!message) {
    return json({ reply: 'Sir, I heard nothing to work with.' }, 400);
  }

  if (!env || !env.GROQ_API_KEY) {
    return json({ reply: 'Sir, my uplink has no key configured. Set GROQ_API_KEY.' }, 500);
  }

  const messages = [
    { role: 'system', content: SYSTEM_PROMPT },
    ...sanitiseHistory(payload.history),
    { role: 'user', content: message.slice(0, 1000) }
  ];

  const models = modelQueue(env);
  let last = { status: 0, detail: '', model: models[0] };

  for (const model of models) {
    let upstream;
    try {
      upstream = await fetch(GROQ_URL, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: 'Bearer ' + env.GROQ_API_KEY
        },
        body: JSON.stringify({
          model,
          messages,
          temperature: 0.7,
          max_tokens: 220,
          top_p: 0.9
        })
      });
    } catch (e) {
      return json({ reply: 'Sir, I cannot reach the core right now.', detail: 'network' }, 502);
    }

    if (!upstream.ok) {
      const detail = await upstream.text().catch(() => '');
      last = { status: upstream.status, detail: detail.slice(0, 400), model };
      /* a retired/renamed model is worth retrying with the next one; a bad key
         or a rate limit is not */
      const retryable = upstream.status === 400 || upstream.status === 404;
      if (retryable && models.indexOf(model) < models.length - 1) continue;
      return json(
        {
          reply: 'Sir, the core rejected my request (' + upstream.status + ').',
          detail: detail.slice(0, 400),
          model
        },
        502
      );
    }

    let data;
    try {
      data = await upstream.json();
    } catch (e) {
      return json({ reply: 'Sir, the core returned something unreadable.' }, 502);
    }

    const choice = data && data.choices && data.choices[0];
    const reply = clean(choice && choice.message && choice.message.content);

    if (!reply) {
      return json({ reply: 'Sir, the core had nothing to say.' }, 502);
    }

    return json({ reply, model });
  }

  return json(
    { reply: 'Sir, the core rejected my request (' + last.status + ').', detail: last.detail, model: last.model },
    502
  );
}

/* ---------------- Fish Audio speech ---------------- */

async function handleTts(request, env) {
  let payload;
  try {
    payload = await request.json();
  } catch (e) {
    return json({ error: 'Request body must be JSON.' }, 400);
  }

  const text = clean(payload && payload.text).slice(0, 600);
  if (!text) return json({ error: 'No text to speak.' }, 400);

  if (!env || !env.FISH_API_KEY) {
    return json({ error: 'FISH_API_KEY is not configured on this Worker.' }, 500);
  }

  const body = {
    text,
    format: 'mp3',
    mp3_bitrate: 128,
    chunk_length: 200
  };
  if (env.FISH_MODEL_ID) body.reference_id = env.FISH_MODEL_ID;

  const models = [];
  if (env.FISH_MODEL) models.push(env.FISH_MODEL);
  FISH_MODELS.forEach((m) => models.push(m));
  const queue = models.filter((m, i) => models.indexOf(m) === i);

  let lastStatus = 0;
  let lastDetail = '';

  for (const model of queue) {
    let upstream;
    try {
      upstream = await fetch(FISH_URL, {
        method: 'POST',
        headers: {
          Authorization: 'Bearer ' + env.FISH_API_KEY,
          'Content-Type': 'application/json',
          model
        },
        body: JSON.stringify(body)
      });
    } catch (e) {
      return json({ error: 'Cannot reach Fish Audio.', detail: 'network' }, 502);
    }

    if (upstream.ok) {
      const type = upstream.headers.get('Content-Type') || 'audio/mpeg';
      return new Response(upstream.body, {
        status: 200,
        headers: Object.assign(
          {
            'Content-Type': type.indexOf('audio') === 0 ? type : 'audio/mpeg',
            'Cache-Control': 'no-store',
            'X-Jarvis-Voice-Model': model
          },
          CORS
        )
      });
    }

    lastStatus = upstream.status;
    lastDetail = (await upstream.text().catch(() => '')).slice(0, 300);

    /* 402 = no credit for this model, 400/404 = model unavailable:
       both are worth trying with the fallback model */
    if (upstream.status === 401) break;
  }

  return json(
    {
      error: 'Fish Audio rejected the request.',
      status: lastStatus,
      detail: lastDetail
    },
    502
  );
}

export default {
  async fetch(request, env) {
    if (request.method === 'OPTIONS') {
      return new Response(null, { status: 204, headers: CORS });
    }

    const url = new URL(request.url);
    const isTts = /\/tts\/?$/.test(url.pathname);

    if (isTts && request.method === 'POST') {
      return handleTts(request, env);
    }

    if (request.method === 'GET' || request.method === 'HEAD') {
      if (!env || !env.ASSETS) {
        return json({ reply: 'Sir, my static assets are not bound to this Worker.' }, 500);
      }
      return env.ASSETS.fetch(request);
    }

    if (request.method !== 'POST') {
      return json({ reply: 'Sir, this uplink only accepts POST requests.' }, 405);
    }

    /* POST / and POST /chat both reach the chat handler; the page uses "/". */
    return handleChat(request, env);
  }
};
