'use strict';
/*
 * RemotePC relay server.
 *
 * The server is deliberately dumb: it routes opaque binary blobs between an
 * "agent" (the laptop) and one or more "viewers" (phones) that have joined the
 * same room. All binary payloads are AES-256-GCM encrypted end-to-end with a
 * key the server never sees, so a compromised relay leaks nothing but traffic
 * timing and the room id (which is itself a hash of the key).
 *
 * Text frames are cleartext JSON control messages and ARE visible to the relay.
 * Only join handshakes and presence notifications travel that way.
 */
const http = require('http');
const { WebSocketServer } = require('ws');

const PORT = process.env.PORT || 10000;
const MAX_PAYLOAD = 16 * 1024 * 1024;
const ROOM_RE = /^[a-f0-9]{32}$/;

/** roomId -> { agent: ws|null, viewers: Set<ws> } */
const rooms = new Map();

function getRoom(id) {
  let r = rooms.get(id);
  if (!r) { r = { agent: null, viewers: new Set() }; rooms.set(id, r); }
  return r;
}
function dropRoomIfEmpty(id) {
  const r = rooms.get(id);
  if (r && !r.agent && r.viewers.size === 0) rooms.delete(id);
}
function sendJson(ws, obj) {
  if (ws && ws.readyState === 1) { try { ws.send(JSON.stringify(obj)); } catch (_) {} }
}

const server = http.createServer((req, res) => {
  const path = (req.url || '/').split('?')[0];
  if (path === '/health' || path === '/') {
    let viewers = 0, agents = 0;
    for (const r of rooms.values()) { viewers += r.viewers.size; if (r.agent) agents++; }
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify({ ok: true, service: 'remotepc-relay', rooms: rooms.size, agents, viewers, ts: Date.now() }));
    return;
  }
  res.writeHead(404, { 'Content-Type': 'text/plain' });
  res.end('not found');
});

const wss = new WebSocketServer({ server, maxPayload: MAX_PAYLOAD });

wss.on('connection', (ws) => {
  ws.isAlive = true;
  ws.room = null;
  ws.role = null;
  ws.on('pong', () => { ws.isAlive = true; });

  // Guard: a socket that never identifies itself gets closed.
  const joinTimer = setTimeout(() => { if (!ws.role) try { ws.close(4000, 'join timeout'); } catch (_) {} }, 15000);

  ws.on('message', (data, isBinary) => {
    if (!isBinary) {
      let msg;
      try { msg = JSON.parse(data.toString('utf8')); } catch (_) { return; }

      if (msg.t === 'join') {
        if (ws.role) return;                                  // already joined
        const room = String(msg.room || '');
        const role = msg.role === 'agent' ? 'agent' : 'viewer';
        if (!ROOM_RE.test(room)) { sendJson(ws, { t: 'error', msg: 'bad room id' }); try { ws.close(4001, 'bad room'); } catch (_) {} return; }

        const r = getRoom(room);
        if (role === 'agent' && r.agent && r.agent !== ws) {
          // A newer agent wins: the old one is probably a dead socket the relay
          // has not reaped yet. Without this a crashed agent locks its own room.
          sendJson(r.agent, { t: 'replaced' });
          try { r.agent.close(4002, 'replaced by new agent'); } catch (_) {}
          r.agent = null;
        }

        clearTimeout(joinTimer);
        ws.room = room; ws.role = role;
        if (role === 'agent') r.agent = ws; else r.viewers.add(ws);

        sendJson(ws, { t: 'joined', role, agentOnline: !!r.agent, viewers: r.viewers.size });
        if (role === 'viewer') {
          sendJson(r.agent, { t: 'viewer_joined', viewers: r.viewers.size });
        } else {
          // Agent (re)appeared: tell waiting viewers, and if any are already
          // present the agent must know to start streaming immediately.
          for (const v of r.viewers) sendJson(v, { t: 'agent_online' });
          if (r.viewers.size > 0) sendJson(ws, { t: 'viewer_joined', viewers: r.viewers.size });
        }
        return;
      }

      if (msg.t === 'ping') { sendJson(ws, { t: 'pong' }); return; }
      return;
    }

    // ---- binary: opaque E2E ciphertext, relayed verbatim ----
    if (!ws.room) return;
    const r = rooms.get(ws.room);
    if (!r) return;
    if (ws.role === 'agent') {
      for (const v of r.viewers) if (v.readyState === 1) { try { v.send(data, { binary: true }); } catch (_) {} }
    } else if (r.agent && r.agent.readyState === 1) {
      try { r.agent.send(data, { binary: true }); } catch (_) {}
    }
  });

  ws.on('close', () => {
    clearTimeout(joinTimer);
    if (!ws.room) return;
    const r = rooms.get(ws.room);
    if (!r) return;
    if (ws.role === 'agent') {
      if (r.agent === ws) r.agent = null;
      for (const v of r.viewers) sendJson(v, { t: 'agent_offline' });
    } else {
      r.viewers.delete(ws);
      sendJson(r.agent, { t: 'viewer_left', viewers: r.viewers.size });
    }
    dropRoomIfEmpty(ws.room);
  });

  ws.on('error', () => { try { ws.terminate(); } catch (_) {} });
});

// Reap half-open sockets. Render's proxy drops idle connections silently, so
// without this the agent's room stays occupied by a ghost.
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) { try { ws.terminate(); } catch (_) {} continue; }
    ws.isAlive = false;
    try { ws.ping(); } catch (_) {}
  }
}, 25000);
wss.on('close', () => clearInterval(heartbeat));

server.listen(PORT, '0.0.0.0', () => {
  console.log(`[relay] listening on :${PORT}`);
});

for (const sig of ['SIGTERM', 'SIGINT']) {
  process.on(sig, () => { console.log(`[relay] ${sig}`); clearInterval(heartbeat); server.close(() => process.exit(0)); setTimeout(() => process.exit(0), 3000); });
}
