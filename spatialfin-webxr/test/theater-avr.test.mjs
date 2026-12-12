import { describe, it, beforeEach, afterEach } from 'node:test';
import assert from 'node:assert/strict';

function createMemoryStorage() {
  const store = new Map();
  return {
    get length() {
      return store.size;
    },
    clear() {
      store.clear();
    },
    getItem(key) {
      return store.has(key) ? store.get(key) : null;
    },
    key(index) {
      return Array.from(store.keys())[index] ?? null;
    },
    removeItem(key) {
      store.delete(key);
    },
    setItem(key, value) {
      store.set(key, String(value));
    },
  };
}

const originalFetch = globalThis.fetch;
globalThis.localStorage = createMemoryStorage();

const theater = await import('../src/theater/TheaterAvrClient.ts');

describe('WebXR Theater Audio (spatialfin-avr) client', () => {
  let fetchCalls;
  let fetchHandler;

  beforeEach(() => {
    globalThis.localStorage.clear();
    fetchCalls = [];
    fetchHandler = async () =>
      new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } });
    globalThis.fetch = async (input, init) => {
      const req = input instanceof Request ? input : new Request(input, init);
      const bodyText = req.method === 'GET' || req.method === 'HEAD' ? null : await req.clone().text();
      fetchCalls.push({
        url: req.url,
        method: req.method,
        headers: Object.fromEntries(req.headers.entries()),
        bodyText,
      });
      return await fetchHandler(req, init);
    };
  });

  afterEach(() => {
    globalThis.fetch = originalFetch;
  });

  it('normalizes AVR URLs and enforces HTTPS mixed-content guard with setup guidance', () => {
    assert.equal(theater.normalizeAvrBaseUrl('192.168.1.90', 'http:'), 'http://192.168.1.90:1984');
    assert.equal(theater.normalizeAvrBaseUrl('192.168.1.90:1986', 'http:'), 'http://192.168.1.90:1986');
    assert.equal(theater.normalizeAvrBaseUrl('[fd00::1]:1986', 'http:'), 'http://[fd00::1]:1986');
    assert.equal(theater.normalizeAvrBaseUrl('avr.lan:1987', 'https:'), 'https://avr.lan:1987');
    assert.equal(
      theater.normalizeAvrBaseUrl('https://avr.lan:1987/', 'https:'),
      'https://avr.lan:1987',
    );

    assert.throws(
      () => theater.normalizeAvrBaseUrl('http://192.168.1.90:1986', 'https:'),
      (err) =>
        err instanceof theater.TheaterAvrError &&
        err.code === 'mixed_content_blocked' &&
        err.message.includes('SPATIALFIN_AVR_CORS_ORIGINS'),
    );
    assert.throws(
      () => theater.normalizeAvrBaseUrl('ftp://192.168.1.90:1986', 'http:'),
      theater.TheaterAvrError,
    );
    assert.throws(
      () => theater.normalizeAvrBaseUrl('http://user:pass@192.168.1.90:1986', 'http:'),
      theater.TheaterAvrError,
    );
  });

  it('formats browser WS ticket subprotocols, credential-free Jellyfin URLs, and Spec 0 envelopes', () => {
    assert.deepEqual(
      theater.buildWsTicketSubprotocols('savr_wst_deadbeef'),
      ['spatialfin-avr.v1', 'ticket.savr_wst_deadbeef'],
    );
    assert.throws(() => theater.buildWsTicketSubprotocols('bad ticket'), theater.TheaterAvrError);

    const streamUrl = theater.buildDirectJellyfinStreamUrl(
      'https://jf.lan:8920/',
      'item-123',
      'src-456',
      2,
    );
    assert.equal(
      streamUrl,
      'https://jf.lan:8920/Videos/item-123/stream?static=true&MediaSourceId=src-456&AudioStreamIndex=2',
    );
    assert.equal(streamUrl.includes('api_key'), false);
    assert.equal(streamUrl.includes('X-Emby-Token'), false);

    const env = theater.buildWsEnvelope(
      'playback.video_timing',
      { barrier_seq: 1, media_pts_us: 5000000, session_id: 'must-be-stripped' },
      { sessionId: 'sess-top', tsUs: 123456 },
    );
    assert.equal(env.v, 1);
    assert.equal(env.type, 'playback.video_timing');
    assert.equal(env.session_id, 'sess-top');
    assert.equal(env.ts_us, 123456);
    assert.equal('session_id' in env.payload, false);
  });

  it('pairs via PIN, persists rooms to localStorage, updates controls with X-Avr-Room-Id, and clears on unpair', async () => {
    fetchHandler = async (req) => {
      if (req.url.endsWith('/api/v1/pair/claim')) {
        return new Response(
          JSON.stringify({ avr_token: 'savr_tok_webxr', server_id: 'avr-11223344' }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (req.url.endsWith('/api/v1/rooms')) {
        assert.equal(req.headers.get('authorization'), 'Bearer savr_tok_webxr');
        return new Response(
          JSON.stringify({
            rooms: [
              {
                room_id: 'room-living',
                room_name: 'Living Room',
                layout: '7.1.4',
                is_default: true,
                speaker_count: 12,
                active: false,
              },
              {
                room_id: 'room-bedroom',
                room_name: 'Bedroom',
                layout: '2.0',
                is_default: false,
                speaker_count: 2,
                active: false,
              },
            ],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (req.url.endsWith('/api/v1/room/controls')) {
        assert.equal(req.headers.get('x-avr-room-id'), 'room-bedroom');
        return new Response(
          JSON.stringify({
            master_volume: 0.65,
            muted: false,
            eq_bypass: true,
            upmix_mode: 'neural_height',
            renderer_mode: 'truehd_vbap',
            active_oamd_objects: 11,
            fallback_active: false,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      return new Response('Not found', { status: 404 });
    };

    const client = new theater.TheaterAvrClient();
    const paired = await client.pairWithPin('https://avr.lan:1987', '123456', 'SpatialFin WebXR', 'https:');
    assert.equal(paired.serverId, 'avr-11223344');
    assert.equal(paired.selectedRoomId, 'room-living');
    assert.equal(paired.rooms.length, 2);

    // Reload from localStorage in a new client instance
    const reloaded = new theater.TheaterAvrClient();
    assert.equal(reloaded.getState().baseUrl, 'https://avr.lan:1987');
    assert.equal(reloaded.getState().selectedRoomId, 'room-living');

    reloaded.selectRoom('room-bedroom');
    await reloaded.updateRoomControls({ master_volume: 0.65, eq_bypass: true, upmix_mode: 'neural_height' });
    assert.equal(reloaded.getState().masterVolume, 0.65);
    assert.equal(reloaded.getState().eqBypass, true);
    assert.equal(reloaded.getState().upmixMode, 'neural_height');
    assert.equal(reloaded.getState().activeOamdObjects, 11);

    reloaded.disconnectAndForget();
    assert.equal(globalThis.localStorage.getItem(theater.THEATER_STORAGE_KEY), null);
    assert.equal(reloaded.getState().enabled, false);
  });

  it('tracks hdmi_output_mode, bitstream_codec, volume_control, CEC steps, and fallback resets', async () => {
    fetchHandler = async (req) => {
      if (req.url.endsWith('/api/v1/pair/claim')) {
        return new Response(
          JSON.stringify({ avr_token: 'savr_tok_bs', server_id: 'avr-11223344' }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (req.url.endsWith('/api/v1/rooms')) {
        return new Response(JSON.stringify({ rooms: [] }), { status: 200 });
      }
      if (req.url.endsWith('/api/v1/room/controls')) {
        const body = JSON.parse(req.bodyText || '{}');
        return new Response(
          JSON.stringify({
            master_volume: 0.5,
            muted: false,
            eq_bypass: false,
            upmix_mode: 'native',
            hdmi_output_mode: body.hdmi_output_mode || 'prefer_bitstream',
            renderer_mode: 'hdmi_bitstream',
            bitstream_codec: 'truehd-atmos',
            volume_control: 'cec',
            hdmi_route_reason: 'auto_object_audio_bitstream',
            fallback_active: false,
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      return new Response('Not found', { status: 404 });
    };

    const client = new theater.TheaterAvrClient();
    await client.pairWithPin('https://avr.lan:1987', '123456', 'SpatialFin WebXR', 'https:');
    await client.updateRoomControls({ hdmi_output_mode: 'prefer_bitstream', cec_step: 'volume_up' });
    const reqBody = JSON.parse(fetchCalls.find((c) => c.url.endsWith('/api/v1/room/controls')).bodyText);
    assert.equal(reqBody.hdmi_output_mode, 'prefer_bitstream');
    assert.equal(reqBody.cec_step, 'volume_up');
    assert.equal(client.getState().hdmiOutputMode, 'prefer_bitstream');
    assert.equal(client.getState().bitstreamCodec, 'truehd-atmos');
    assert.equal(client.getState().volumeControl, 'cec');
    assert.equal(client.getState().hdmiRouteReason, 'auto_object_audio_bitstream');

    client.handleIncomingFrame(JSON.stringify({
      v: 1,
      type: 'decoder.fallback',
      session_id: 's1',
      ts_us: 10,
      payload: {
        from_chain: 'truehd-atmos -> iec61937-spdif -> alsa-hdmi',
        to_chain: 'truehd -> truehd+vbap(7.1.4) -> rust-dsp -> sendspin',
        codec_active: 'truehd',
        renderer_mode: 'truehd_vbap',
        reason: 'alsa_bitstream_open_failed',
      },
    }));
    assert.equal(client.getState().rendererMode, 'truehd_vbap');
    assert.equal(client.getState().bitstreamCodec, null);
    assert.equal(client.getState().volumeControl, 'software');
    assert.equal(client.getState().fallbackActive, true);
  });

  it('ignores additive Phase 1/2/3 WS events and extra telemetry fields without disconnecting', async () => {
    fetchHandler = async (req) => {
      if (req.url.endsWith('/api/v1/pair/claim')) {
        return new Response(
          JSON.stringify({ avr_token: 'savr_tok_compat', server_id: 'avr-11223344' }),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (req.url.endsWith('/api/v1/rooms')) {
        return new Response(JSON.stringify({ rooms: [] }), { status: 200 });
      }
      return new Response('Not found', { status: 404 });
    };

    const client = new theater.TheaterAvrClient();
    await client.pairWithPin('https://avr.lan:1987', '123456', 'SpatialFin WebXR', 'https:');
    assert.equal(client.getState().enabled, true);

    // Unknown additive Phase 1 push events must be ignored safely without throwing or clearing session state
    client.handleIncomingFrame(JSON.stringify({
      v: 1,
      type: 'playback.audio_interrupted',
      session_id: 's1',
      ts_us: 100,
      payload: {
        barrier_seq: 1,
        stage: 'ingest',
        code: 'http_timeout',
        retryable: true,
        recovering: true,
        recovery_budget_ms: 4500,
      },
    }));
    client.handleIncomingFrame(JSON.stringify({
      v: 1,
      type: 'playback.audio_recovered',
      session_id: 's1',
      ts_us: 200,
      payload: {
        barrier_seq: 1,
        stage: 'ingest',
        elapsed_ms: 620,
      },
    }));
    // Additive Phase 1/2 telemetry fields must parse cleanly without disturbing existing state
    client.handleIncomingFrame(JSON.stringify({
      v: 1,
      type: 'telemetry.session',
      session_id: 's1',
      ts_us: 300,
      payload: {
        state: 'playing',
        codec_active: 'truehd',
        renderer_mode: 'hdmi_bitstream',
        active_decode_chain: 'truehd-atmos -> iec61937-spdif -> alsa-hdmi',
        bitstream_codec: 'truehd-atmos',
        volume_control: 'cec',
        drift_us: 120,
        resampler_ppm: 0.0,
        dsp_group_delay_us: 0,
        master_volume: 0.8,
        muted: false,
        eq_bypass: false,
        upmix_mode: 'native',
        ma_zone_state: 'paused_for_cinema',
        speakers: [],
        pipeline_health: 'streaming',
        recovery_counters: { http_retries: 1, decode_skips: 0, alsa_xruns: 0, alsa_reopens: 0 },
        delay_budget_us: {
          decode_prime_us: 10000,
          sendspin_buffer_us: 80000,
          actual_preroll_us: 80000,
          dsp_group_delay_us: 0,
          effective_hw_delay_us: 145000,
          max_air_flight_us: 8000,
          launch_margin_us: 40000,
          total_lead_us: 283000,
        },
        hw_delay_source: 'auto_sync',
        delay_key: 'local-hdmi-0:bitstream:truehd',
      },
    }));

    assert.equal(client.getState().enabled, true);
    assert.equal(client.getState().rendererMode, 'hdmi_bitstream');
    assert.equal(client.getState().bitstreamCodec, 'truehd-atmos');
    assert.equal(client.getState().volumeControl, 'cec');
  });
});
