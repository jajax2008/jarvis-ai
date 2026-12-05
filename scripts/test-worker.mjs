/**
 * Local check for the Worker's conversation contract.
 *
 * Imports worker.js directly and replaces global fetch with a scripted Groq
 * stand-in, so the tool loop (web_search, save/recall memory, device actions),
 * the KV memory binding and the /tts proxy can all be exercised without a real
 * API key. This is the Node half of scripts/verify-all.mjs.
 */
import assert from 'node:assert/strict';

export async function runWorkerTests() {
  const worker = (await import('../worker.js' + '?t=' + Date.now())).default;
  const results = [];
  const kv = new Map();

  const realFetch = globalThis.fetch;
  const calls = { groq: 0, search: 0 };

  function groqReply(content, toolCalls) {
    return new Response(
      JSON.stringify({
        choices: [
          {
            message: Object.assign({ role: 'assistant', content: content || '' }, toolCalls ? { tool_calls: toolCalls } : {})
          }
        ]
      }),
      { status: 200, headers: { 'Content-Type': 'application/json' } }
    );
  }

  function tool(name, args) {
    return { id: 'call_' + Math.random().toString(36).slice(2), type: 'function', function: { name, arguments: JSON.stringify(args) } };
  }

  globalThis.fetch = async (url, init) => {
    const href = String(url);

    if (href.includes('api.groq.com')) {
      calls.groq++;
      const body = JSON.parse(init.body);
      const last = body.messages[body.messages.length - 1];
      const hasTool = body.messages.some((m) => m.role === 'tool');

      if (body.model !== 'openai/gpt-oss-120b') return groqReply('wrong model');

      const observed = body.messages.some((m) => m.role === 'system' && String(m.content).indexOf('Device observations') >= 0);
      if (observed) {
        return groqReply('Your screen shows a conversation with Sam, Sir.');
      }

      if (body.tools && !hasTool) {
        const user = body.messages.filter((m) => m.role === 'user').pop();
        const text = (user ? user.content : '').toLowerCase();
        if (text.includes('weather') || text.includes('news')) {
          return groqReply('', [tool('web_search', { query: 'weather london' })]);
        }
        if (text.includes('what do you remember')) {
          return groqReply('', [tool('recall_memory', {})]);
        }
        if (text.includes('remember')) {
          return groqReply('', [tool('save_memory', { fact: 'Sir prefers tea over coffee.' })]);
        }
        if (text.includes('youtube')) {
          return groqReply('', [tool('open_app', { app: 'YouTube' })]);
        }
        if (text.includes('screen')) {
          return groqReply('', [tool('read_screen', {})]);
        }
        return groqReply('At once, Sir. The core is listening.');
      }

      if (hasTool) {
        const toolMessage = body.messages.filter((m) => m.role === 'tool').pop();
        const payload = JSON.parse(toolMessage.content);
        if (payload.results) return groqReply('It is raining in London, Sir.');
        if (payload.saved !== undefined) return groqReply(payload.saved ? 'Noted, Sir.' : 'Memory is not configured, Sir.');
        if (payload.memories) return groqReply('You prefer tea, Sir.');
        if (payload.queued) return groqReply('Opening it now, Sir.');
        if (typeof payload.result === 'string') return groqReply('Your screen shows a conversation, Sir.');
        return groqReply('Right away, Sir.');
      }
      return groqReply('At once, Sir.');
    }

    if (href.includes('tavily.com')) {
      calls.search++;
      return new Response(
        JSON.stringify({ answer: 'Light rain', results: [{ title: 'London weather', content: 'Light rain, 11C', url: 'https://example.com' }] }),
        { status: 200 }
      );
    }

    if (href.includes('api.fish.audio')) {
      return new Response(new Uint8Array([0x49, 0x44, 0x33, 0x04, 0x00, 0x00]), {
        status: 200,
        headers: { 'Content-Type': 'audio/mpeg' }
      });
    }

    return realFetch(url, init);
  };

  const env = {
    GROQ_API_KEY: 'test-key',
    TAVILY_API_KEY: 'test-search',
    FISH_API_KEY: 'test-fish',
    JARVIS_MEMORY: {
      async get(key) {
        return kv.get(key) || null;
      },
      async put(key, value) {
        kv.set(key, value);
      }
    }
  };

  async function post(path, payload, extraEnv) {
    const response = await worker.fetch(
      new Request('https://jarvis.test' + path, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
      }),
      Object.assign({}, env, extraEnv || {})
    );
    const text = await response.text();
    let json = null;
    try {
      json = JSON.parse(text);
    } catch (e) {
      json = null;
    }
    return { status: response.status, json, text, response };
  }

  const check = (name, fn) => {
    try {
      fn();
      results.push({ name, ok: true });
    } catch (error) {
      results.push({ name, ok: false, detail: error.message });
    }
  };

  /* 1. normal reply */
  {
    const r = await post('/chat', { message: 'hello there', history: [] });
    check('chat returns a reply', () => {
      assert.equal(r.status, 200);
      assert.ok(r.json.reply.length > 0);
      assert.equal(r.json.model, 'openai/gpt-oss-120b');
      assert.deepEqual(r.json.actions, []);
    });
  }

  /* 2. live search tool */
  {
    const r = await post('/chat', { message: 'what is the weather like today', history: [] });
    check('chat runs web_search for live questions', () => {
      assert.equal(r.status, 200);
      assert.match(r.json.reply, /raining/i);
      assert.ok(calls.search > 0);
    });
  }

  /* 3. save + recall memory through KV */
  {
    const saved = await post('/chat', { message: 'remember that I prefer tea', history: [] });
    check('save_memory writes KV', () => {
      assert.equal(saved.status, 200);
      assert.ok(kv.get('jarvis:memories').includes('tea'));
    });

    const recalled = await post('/chat', { message: 'what do you remember about me', history: [] });
    check('recall_memory reads KV', () => {
      assert.equal(recalled.status, 200);
      assert.match(recalled.json.reply, /tea/i);
    });
  }

  /* 4. device action JSON */
  {
    const r = await post('/chat', { message: 'open YouTube please', history: [] });
    check('chat returns structured device actions', () => {
      assert.equal(r.status, 200);
      assert.equal(r.json.actions.length, 1);
      assert.equal(r.json.actions[0].type, 'open_app');
      assert.equal(r.json.actions[0].app, 'YouTube');
    });
  }

  /* 5. observations are fed back to the model */
  {
    const r = await post('/chat', {
      message: 'what is on my screen',
      history: [],
      observations: [{ action: 'read_screen', ok: true, result: 'a conversation with Sam' }]
    });
    check('observations reach the model', () => {
      assert.equal(r.status, 200);
      assert.match(r.json.reply, /screen/i);
    });
  }

  /* 6. long replies are not truncated */
  {
    const longReply = 'Sir, the explanation is long. '.repeat(30);
    const original = globalThis.fetch;
    globalThis.fetch = async (url, init) => {
      if (String(url).includes('api.groq.com')) {
        const body = JSON.parse(init.body);
        if (body.tools) return groqReply(longReply);
        return groqReply(longReply);
      }
      return original(url, init);
    };
    const r = await post('/chat', { message: 'explain everything', history: [] });
    globalThis.fetch = original;
    check('no 400-character reply cap', () => {
      assert.equal(r.status, 200);
      assert.ok(r.json.reply.length > 500, 'reply was truncated to ' + r.json.reply.length);
    });
  }

  /* 7. memory works when KV is unbound */
  {
    const r = await post('/chat', { message: 'remember that I like jazz', history: [] }, { JARVIS_MEMORY: undefined });
    check('unbound KV degrades gracefully', () => {
      assert.equal(r.status, 200);
      assert.match(r.json.reply, /memory is not configured/i);
    });
  }

  /* 8. TTS proxy */
  {
    const r = await post('/tts', { text: 'At your service, Sir.' });
    check('/tts proxies audio/mpeg', () => {
      assert.equal(r.status, 200);
      assert.equal(r.response.headers.get('Content-Type'), 'audio/mpeg');
    });

    const empty = await post('/tts', { text: '' });
    check('/tts rejects empty text', () => assert.equal(empty.status, 400));
  }

  /* 9. the custom voice is pinned: free model first, reference_id always sent */
  {
    const seen = [];
    const original = globalThis.fetch;
    globalThis.fetch = async (url, init) => {
      if (String(url).includes('api.fish.audio')) {
        seen.push({ model: init.headers.model, body: JSON.parse(init.body) });
        return new Response(new Uint8Array([0x49, 0x44, 0x33]), {
          status: 200,
          headers: { 'Content-Type': 'audio/mpeg' }
        });
      }
      return original(url, init);
    };
    const r = await post('/tts', { text: 'Good evening, Sir.', voice_id: 'voice-abc' });
    globalThis.fetch = original;

    check('/tts uses the working free model first', () => {
      assert.equal(r.status, 200);
      assert.equal(seen[0].model, 's3-pro-free');
      assert.notEqual(seen[0].model, 's2.1-pro-free');
    });

    check('/tts pins the custom voice with reference_id', () => {
      assert.equal(seen[0].body.reference_id, 'voice-abc');
      assert.equal(r.response.headers.get('X-Jarvis-Voice-Id'), 'voice-abc');
    });
  }

  /* 10. a broken core still returns something speakable */
  {
    const original = globalThis.fetch;
    globalThis.fetch = async (url, init) => {
      if (String(url).includes('api.groq.com')) {
        return new Response('upstream down', { status: 503 });
      }
      return original(url, init);
    };
    const r = await post('/chat', { message: 'hello', history: [] });
    globalThis.fetch = original;
    check('a failed core returns a spoken reply, not silence', () => {
      assert.equal(r.status, 503);
      assert.equal(typeof r.json.reply, 'string');
      assert.ok(r.json.reply.length > 0);
      assert.equal(r.json.retryable, true);
    });
  }

  /* 11. health endpoint for the phone's uplink check */
  {
    const response = await worker.fetch(new Request('https://jarvis.test/health'), env);
    const json = await response.json();
    check('/health reports the uplink state', () => {
      assert.equal(response.status, 200);
      assert.equal(json.ok, true);
      assert.equal(json.chat, true);
      assert.equal(json.tts, true);
      assert.ok(json.models.length > 0);
    });
  }

  /* 12. missing key is a clean JSON error */
  {
    const r = await post('/chat', { message: 'hi' }, { GROQ_API_KEY: undefined });
    check('missing GROQ_API_KEY is a clean error', () => {
      assert.equal(r.status, 500);
      assert.ok(r.json && r.json.reply);
    });
  }

  globalThis.fetch = realFetch;
  return results;
}

if (import.meta.url === 'file://' + process.argv[1]) {
  const results = await runWorkerTests();
  let failed = 0;
  for (const result of results) {
    console.log((result.ok ? 'PASS  ' : 'FAIL  ') + result.name + (result.detail ? ' — ' + result.detail : ''));
    if (!result.ok) failed++;
  }
  process.exit(failed ? 1 : 0);
}
