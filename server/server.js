const express = require('express');
const crypto = require('crypto');
const http = require('http');
const { Server } = require('socket.io');

const mysql = require('mysql2/promise');

// Session history in TiDB. Skipped when DATABASE_URL is not set.
const db = process.env.DATABASE_URL && mysql.createPool({
  uri: process.env.DATABASE_URL, ssl: { minVersion: 'TLSv1.2', rejectUnauthorized: true }
});
const query = (sql, values) => db ? db.execute(sql, values).catch(e => console.error('TiDB:', e.message)) : null;
query(`CREATE TABLE IF NOT EXISTS sessions (
  id CHAR(36) PRIMARY KEY,
  viewer_name VARCHAR(40) NOT NULL,
  started_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  ended_at TIMESTAMP NULL,
  INDEX (started_at))`);

const app = express();
app.use(express.static(__dirname + '/public'));
const server = http.createServer(app);
const io = new Server(server);

const ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const codes = new Map(); // code -> { host, expires }
const tries = new Map(); // ip -> { n, reset }

const ice = [{ urls: 'stun:stun.l.google.com:19302' }];
if (process.env.TURN_URL) ice.push({
  urls: process.env.TURN_URL, username: process.env.TURN_USER, credential: process.env.TURN_PASS
});

function end(socket) {
  const peer = socket.data.peer;
  if (!peer) return;
  const id = socket.data.session || peer.data.session;
  if (id) query('UPDATE sessions SET ended_at = CURRENT_TIMESTAMP WHERE id = ?', [id]);
  socket.data.session = peer.data.session = null;
  socket.data.peer = null;
  peer.data.peer = null;
  peer.emit('ended');
  socket.emit('ended');
}

function dropCode(socket) {
  for (const [c, v] of codes) if (v.host === socket) codes.delete(c);
}

io.on('connection', socket => {
  const fwd = socket.handshake.headers['x-forwarded-for'];
  const ip = fwd ? fwd.split(',').pop().trim() : socket.handshake.address;

  socket.on('create', () => {
    dropCode(socket);
    const code = Array.from({ length: 8 }, () => ALPHABET[crypto.randomInt(ALPHABET.length)]).join('');
    codes.set(code, { host: socket, expires: Date.now() + 180000 });
    socket.emit('code', { code });
  });

  socket.on('join', (msg) => {
    const now = Date.now();
    let t = tries.get(ip);
    if (!t || now > t.reset) tries.set(ip, t = { n: 0, reset: now + 60000 });
    if (++t.n > 5) return socket.emit('fail', 'Too many tries. Wait one minute.');
    const code = String(msg?.code || '').toUpperCase();
    const entry = codes.get(code);
    if (!entry || entry.expires < now) return socket.emit('fail', 'Code is wrong or expired.');
    if (entry.host.data.peer || entry.host.data.pending) return socket.emit('fail', 'Phone is busy.');
    codes.delete(code);
    entry.host.data.pending = socket;
    socket.data.name = String(msg?.name || 'Browser').slice(0, 40);
    entry.host.emit('request', { name: String(msg?.name || 'Browser').slice(0, 40) });
  });

  socket.on('decision', (msg) => {
    const viewer = socket.data.pending;
    socket.data.pending = null;
    if (!viewer || !viewer.connected) return socket.emit('ended');
    if (!msg?.ok) return viewer.emit('fail', 'The phone owner rejected the request.');
    socket.data.peer = viewer;
    viewer.data.peer = socket;
    socket.data.session = crypto.randomUUID();
    query('INSERT INTO sessions (id, viewer_name) VALUES (?, ?)', [socket.data.session, viewer.data.name]);
    viewer.emit('approved', { ice });
    socket.emit('start', { ice });
  });

  // Relay WebRTC messages only between an approved pair
  socket.on('signal', data => socket.data.peer?.emit('signal', data));
  socket.on('stop', () => end(socket));
  socket.on('disconnect', () => { dropCode(socket); end(socket); });
});

server.listen(process.env.PORT || 3000, () => console.log('Server running'));
