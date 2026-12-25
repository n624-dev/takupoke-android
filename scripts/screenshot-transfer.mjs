import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

// Moves screenshots through the job log, without artifact or cache storage.
// The pictures come from a fresh offline test install with made-up data only.
const marker = 'TAKUPOKE_SCREENSHOT ';
const magic = Buffer.from('89504e470d0a1a0a', 'hex');
const namePattern = /^[a-z0-9]+(-[a-z0-9]+)*\.png$/;
const imageLimit = 2 * 1024 * 1024;
const countLimit = 400;
const totalLimit = 96 * 1024 * 1024;
const chunkLength = 8192;

const digest = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
const validPNG = bytes => bytes.length > 8 && bytes.length <= imageLimit && bytes.subarray(0, 8).equals(magic);
const validName = name => typeof name === 'string' && name.length <= 100 && namePattern.test(name);

function encode(directory) {
  const names = fs.readdirSync(directory).sort();
  if (!names.length || names.length > countLimit) throw Error(`Unexpected number of screenshots: ${names.length}`);
  const images = names.map(name => {
    const bytes = fs.readFileSync(path.join(directory, name));
    if (!validName(name) || !validPNG(bytes)) throw Error(`Invalid screenshot: ${name}`);
    return { name, bytes };
  });
  if (images.reduce((sum, image) => sum + image.bytes.length, 0) > totalLimit) throw Error('Screenshots too large');
  const lines = [];
  const emit = record => lines.push(marker + JSON.stringify(record));
  for (const { name, bytes } of images) {
    emit({ type: 'begin', name, size: bytes.length, sha256: digest(bytes) });
    const data = bytes.toString('base64');
    for (let offset = 0; offset < data.length; offset += chunkLength) {
      emit({ type: 'chunk', name, offset, data: data.slice(offset, offset + chunkLength) });
    }
    emit({ type: 'end', name });
  }
  // The decoder refuses a log in which a picture of this list is missing.
  emit({ type: 'complete', names });
  process.stdout.write(lines.join('\n') + '\n');
}

function decode(source, destination) {
  if (fs.statSync(source).size > totalLimit * 1.5) throw Error('Log too large');
  const pending = new Map();
  const completed = new Map();
  let expected = null;
  for (const line of fs.readFileSync(source, 'utf8').split('\n')) {
    const index = line.indexOf(marker + '{');
    if (index < 0) continue;
    const record = JSON.parse(line.slice(index + marker.length));
    if (expected) throw Error('Record after the end');
    if (record.type === 'complete') {
      if (!Array.isArray(record.names) || !record.names.every(validName)) throw Error('Invalid screenshot list');
      expected = record.names;
      continue;
    }
    if (!validName(record.name)) throw Error('Invalid screenshot name');
    const current = pending.get(record.name);
    if (record.type === 'begin') {
      const known = current || completed.has(record.name);
      const size = Number.isInteger(record.size) && record.size > 8 && record.size <= imageLimit;
      if (known || !size || !/^[a-f0-9]{64}$/.test(record.sha256)) throw Error('Invalid screenshot header');
      if (completed.size + pending.size >= countLimit) throw Error('Too many screenshots');
      pending.set(record.name, { size: record.size, sha256: record.sha256, parts: [], length: 0 });
    } else if (record.type === 'chunk') {
      const text = typeof record.data === 'string' && record.data.length <= chunkLength && /^[A-Za-z0-9+/]+={0,2}$/.test(record.data);
      if (!current || !text || record.offset !== current.length) throw Error('Invalid screenshot chunk');
      current.length += record.data.length;
      if (current.length > Math.ceil(imageLimit / 3) * 4) throw Error('Screenshot too large');
      current.parts.push(record.data);
    } else if (record.type === 'end') {
      if (!current) throw Error('Missing screenshot header');
      const bytes = Buffer.from(current.parts.join(''), 'base64');
      if (!validPNG(bytes) || bytes.length !== current.size || digest(bytes) !== current.sha256) throw Error('Screenshot checksum mismatch');
      pending.delete(record.name);
      completed.set(record.name, bytes);
    } else throw Error('Unknown screenshot record');
  }
  if (!expected || pending.size || completed.size !== expected.length || !expected.every(name => completed.has(name))) {
    throw Error('Incomplete screenshot run');
  }
  fs.mkdirSync(destination, { recursive: true, mode: 0o700 });
  for (const [name, bytes] of completed) {
    fs.writeFileSync(path.join(destination, name), bytes, { flag: 'wx', mode: 0o600 });
  }
  process.stdout.write(`${completed.size} screenshots verified with SHA-256\n`);
}

const [mode, source, destination] = process.argv.slice(2);
if (mode === 'encode' && source) encode(source);
else if (mode === 'decode' && source && destination) decode(source, destination);
else throw Error('Usage: screenshot-transfer.mjs encode DIRECTORY | decode JOB_LOG PRIVATE_OUTPUT_DIRECTORY');
