/**
 * J.A.R.V.I.S. uplink — Cloudflare Worker
 *
 * POST /  { "message": "...", "history": [{ "role": "user"|"assistant", "content": "..." }] }
 *   ->   { "reply": "..." }
 *
 * Env: GROQ_API_KEY (secret)  |  optional: GROQ_MODEL
 */

const GROQ_URL = 'https://api.groq.com/openai/v1/chat/completions';
const DEFAULT_MODEL = 'llama-3.3-70b-versatile';

const SYSTEM_PROMPT =
  "You are J.A.R.V.I.S., Tony Stark's artificial intelligence: a dry, unflappable British butler. " +
  "Always address the user as 'Sir'. Answer in at most 2-3 short sentences. " +
  "Never use markdown, bullet points, asterisks, code formatting or emojis — your words are read aloud. " +
  "Be witty in an understated, clipped way. If you do not know something, say so plainly rather than inventing it. " +
  "Never mention that you are a language model or break character.";

const CORS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Methods': 'POST, OPTIONS',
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

export default {
  async fetch(request, env) {
    if (request.method === 'OPTIONS') {
      return new Response(null, { status: 204, headers: CORS });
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

    let upstream;
    try {
      upstream = await fetch(GROQ_URL, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: 'Bearer ' + env.GROQ_API_KEY
        },
        body: JSON.stringify({
          model: env.GROQ_MODEL || DEFAULT_MODEL,
          messages,
          temperature: 0.7,
          max_tokens: 220,
          top_p: 0.9
        })
      });
    } catch (e) {
      return json({ reply: 'Sir, I cannot reach the core right now.' }, 502);
    }

    if (!upstream.ok) {
      const detail = await upstream.text().catch(() => '');
      return json(
        { reply: 'Sir, the core rejected my request (' + upstream.status + ').', detail: detail.slice(0, 400) },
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

    return json({ reply });
  }
};
