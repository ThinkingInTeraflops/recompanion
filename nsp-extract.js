#!/usr/bin/env node
// nsp-extract: unpack the ExeFS and RomFS from Nintendo Switch .nsp dumps.
// No dependencies beyond Node.js. Requires your own console's prod.keys.
'use strict';
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');

const NONE = 0xFFFFFFFF;
const CHUNK = 4 * 1024 * 1024;

// ---------------------------------------------------------------- crypto

function ecb(key, data, encrypt) {
  const c = (encrypt ? crypto.createCipheriv : crypto.createDecipheriv)('aes-128-ecb', key, null);
  c.setAutoPadding(false);
  return Buffer.concat([c.update(data), c.final()]);
}

function ctr(key, iv, data) {
  const c = crypto.createDecipheriv('aes-128-ctr', key, iv);
  return Buffer.concat([c.update(data), c.final()]);
}

// AES-XTS with Nintendo's big-endian sector tweak (standard XTS libs differ).
function xts(key, data, sector, encrypt, sectorSize = 0x200) {
  const k1 = key.subarray(0, 16), k2 = key.subarray(16, 32);
  const out = Buffer.alloc(data.length);
  for (let off = 0; off < data.length; off += sectorSize, sector++) {
    const sn = Buffer.alloc(16);
    sn.writeBigUInt64BE(BigInt(sector), 8);
    let t = ecb(k2, sn, true);
    const tw = Buffer.alloc(sectorSize);
    for (let b = 0; b < sectorSize; b += 16) {
      t.copy(tw, b);
      const nt = Buffer.alloc(16);
      let carry = 0;
      for (let i = 0; i < 16; i++) {
        const v = (t[i] << 1) | carry;
        nt[i] = v & 0xff;
        carry = v >> 8;
      }
      if (carry) nt[0] ^= 0x87;
      t = nt;
    }
    const chunk = Buffer.from(data.subarray(off, off + sectorSize));
    for (let i = 0; i < chunk.length; i++) chunk[i] ^= tw[i];
    const d = ecb(k1, chunk, encrypt);
    for (let i = 0; i < d.length; i++) d[i] ^= tw[i];
    d.copy(out, off);
  }
  return out;
}

// ---------------------------------------------------------------- helpers

function loadKeys(file) {
  const keys = {};
  for (const line of fs.readFileSync(file, 'utf8').split(/\r?\n/)) {
    const m = line.match(/^\s*([A-Za-z0-9_]+)\s*=\s*([0-9A-Fa-f]+)\s*$/);
    if (m) keys[m[1].toLowerCase()] = Buffer.from(m[2], 'hex');
  }
  return keys;
}

function findKeysFile(explicit) {
  const candidates = explicit ? [explicit] : [
    path.join(process.cwd(), 'prod.keys'),
    path.join(__dirname, 'prod.keys'),
    path.join(os.homedir(), '.switch', 'prod.keys'),
  ];
  return candidates.find(f => fs.existsSync(f)) || null;
}

function needKey(keys, name) {
  if (!keys[name]) throw new Error(`key "${name}" is missing from your keys file (re-dump keys on current firmware)`);
  return keys[name];
}

function readAt(fd, pos, len) {
  const buf = Buffer.alloc(len);
  let got = 0;
  while (got < len) {
    const n = fs.readSync(fd, buf, got, len - got, pos + got);
    if (n === 0) throw new Error('unexpected end of file (truncated dump?)');
    got += n;
  }
  return buf;
}

const u64 = (buf, off) => Number(buf.readBigUInt64LE(off));
const isZero = buf => buf.every(b => b === 0);
const hex2 = n => n.toString(16).padStart(2, '0');

function cstr(buf, off) {
  let end = off;
  while (end < buf.length && buf[end] !== 0) end++;
  return buf.toString('utf8', off, end);
}

// Keep extracted names inside the output folder and legal on Windows.
function safeName(name) {
  const s = name.replace(/[\\/:*?"<>|\x00-\x1f]/g, '_');
  return (s === '' || s === '.' || s === '..') ? '_' : s;
}

function copyOut(reader, off, size, dest, onBytes) {
  const out = fs.openSync(dest, 'w');
  try {
    for (let done = 0; done < size;) {
      const n = Math.min(CHUNK, size - done);
      fs.writeSync(out, reader.read(off + done, n));
      done += n;
      if (onBytes) onBytes(n);
    }
  } finally {
    fs.closeSync(out);
  }
}

// ---------------------------------------------------------------- PFS0

// reader: { read(offset, length) }. Returns entries with offsets absolute in the reader.
function parsePfs0(reader, base) {
  const h = reader.read(base, 0x10);
  if (h.toString('latin1', 0, 4) !== 'PFS0') throw new Error('not a PFS0 partition (bad magic)');
  const count = h.readUInt32LE(4), strSize = h.readUInt32LE(8);
  const table = reader.read(base + 0x10, count * 0x18 + strSize);
  const dataStart = base + 0x10 + count * 0x18 + strSize;
  const entries = [];
  for (let i = 0; i < count; i++) {
    const e = i * 0x18;
    entries.push({
      name: cstr(table, count * 0x18 + table.readUInt32LE(e + 0x10)),
      offset: dataStart + u64(table, e),
      size: u64(table, e + 8),
    });
  }
  return entries;
}

// The list* functions create the folders and return copy jobs { off, size, dest },
// so the total size is known before any file data is written.
function listPfs0(reader, base, outDir) {
  const entries = parsePfs0(reader, base);
  fs.mkdirSync(outDir, { recursive: true });
  return entries.map(e => ({ off: e.offset, size: e.size, dest: path.join(outDir, safeName(e.name)) }));
}

// ---------------------------------------------------------------- RomFS

function listRomfs(reader, base, outDir) {
  const h = reader.read(base, 0x50);
  if (u64(h, 0) !== 0x50) throw new Error('not a RomFS image (bad header)');
  const dirs = reader.read(base + u64(h, 0x18), u64(h, 0x20));
  const files = reader.read(base + u64(h, 0x38), u64(h, 0x40));
  const dataOff = base + u64(h, 0x48);
  const jobs = [];
  const stack = [{ off: 0, dir: outDir }];
  while (stack.length) {
    const { off, dir } = stack.pop();
    fs.mkdirSync(dir, { recursive: true });
    for (let f = dirs.readUInt32LE(off + 0xC); f !== NONE; f = files.readUInt32LE(f + 4)) {
      const nameLen = files.readUInt32LE(f + 0x1C);
      const name = files.toString('utf8', f + 0x20, f + 0x20 + nameLen);
      jobs.push({ off: dataOff + u64(files, f + 8), size: u64(files, f + 0x10), dest: path.join(dir, safeName(name)) });
    }
    for (let c = dirs.readUInt32LE(off + 8); c !== NONE; c = dirs.readUInt32LE(c + 4)) {
      const nameLen = dirs.readUInt32LE(c + 0x14);
      const name = dirs.toString('utf8', c + 0x18, c + 0x18 + nameLen);
      stack.push({ off: c, dir: path.join(dir, safeName(name)) });
    }
  }
  return jobs;
}

// ---------------------------------------------------------------- tickets

const SIG_SIZES = { 0x10000: 0x23C, 0x10001: 0x13C, 0x10002: 0x7C, 0x10003: 0x23C, 0x10004: 0x13C, 0x10005: 0x7C };

// Returns { rightsId (hex), encKey } for common tickets, or null.
function parseTicket(buf) {
  const sig = SIG_SIZES[buf.readUInt32LE(0)];
  if (!sig) return null;
  const body = 4 + sig;
  if (buf.length < body + 0x170) return null;
  return {
    rightsId: buf.toString('hex', body + 0x160, body + 0x170),
    encKey: Buffer.from(buf.subarray(body + 0x40, body + 0x50)),
    personalized: buf[body + 0x141] !== 0,
  };
}

// ---------------------------------------------------------------- NCA

const CONTENT_TYPES = ['Program', 'Meta', 'Control', 'Manual', 'Data', 'PublicData'];

function openNca(fd, base, keys, tickets) {
  const hdr = xts(needKey(keys, 'header_key'), readAt(fd, base, 0xC00), 0, false);
  const magic = hdr.toString('latin1', 0x200, 0x204);
  if (magic !== 'NCA3') {
    if (magic === 'NCA2' || magic === 'NCA0') throw new Error(`${magic} format is not supported`);
    throw new Error('NCA header did not decrypt - header_key in your keys file is wrong');
  }
  const keyGen = Math.max(hdr[0x206], hdr[0x220]);
  const mkey = hex2(keyGen > 0 ? keyGen - 1 : 0);
  const rightsId = hdr.subarray(0x230, 0x240);
  const nca = {
    contentType: CONTENT_TYPES[hdr[0x205]] || `Unknown(${hdr[0x205]})`,
    titleId: hdr.readBigUInt64LE(0x210).toString(16).padStart(16, '0'),
    sections: [],
  };

  let cachedKey = null;
  const sectionKey = () => {
    if (cachedKey) return cachedKey;
    if (!isZero(rightsId)) {
      const tik = tickets[rightsId.toString('hex')];
      if (!tik) throw new Error(`no ticket in the NSP for rights id ${rightsId.toString('hex')}`);
      if (tik.personalized) throw new Error('ticket is personalized (console-unique); re-dump with the "remove console-specific data" option');
      cachedKey = ecb(needKey(keys, `titlekek_${mkey}`), tik.encKey, false);
    } else {
      const kind = ['application', 'ocean', 'system'][hdr[0x207]] || 'application';
      const area = ecb(needKey(keys, `key_area_key_${kind}_${mkey}`), hdr.subarray(0x300, 0x340), false);
      cachedKey = area.subarray(0x20, 0x30);
    }
    return cachedKey;
  };

  for (let i = 0; i < 4; i++) {
    const start = hdr.readUInt32LE(0x240 + i * 0x10) * 0x200;
    const end = hdr.readUInt32LE(0x244 + i * 0x10) * 0x200;
    if (end <= start) continue;
    const fh = hdr.subarray(0x400 + i * 0x200, 0x600 + i * 0x200);
    const fsType = fh[2], hashType = fh[3], encType = fh[4];
    const ctrHi = Buffer.from(fh.subarray(0x140, 0x148)).reverse();

    let unsupported = null;
    if (encType === 4 || encType === 6 || u64(fh, 0x108) !== 0) {
      unsupported = 'this is an update patch (BKTR) that only works layered on the base game';
    } else if (fh.readUInt16LE(0x170) !== 0) {
      unsupported = 'sparse storage is not supported';
    } else if (u64(fh, 0x180) !== 0) {
      unsupported = 'NCA-level compression is not supported';
    } else if (![1, 3, 5].includes(encType)) {
      unsupported = `encryption type ${encType} is not supported`;
    }

    let dataOffset = 0;
    if (hashType === 2 || hashType === 5) dataOffset = u64(fh, 0x40);       // HierarchicalSha256 -> PFS0
    else if (hashType === 3 || hashType === 6) dataOffset = u64(fh, 0x90);  // IVFC level 6 -> RomFS

    const read = (off, len) => {
      if (encType === 1) return readAt(fd, base + start + off, len);
      const abs = start + off;
      const aligned = abs - (abs % 16), pad = abs - aligned;
      const iv = Buffer.alloc(16);
      ctrHi.copy(iv, 0);
      iv.writeBigUInt64BE(BigInt(aligned / 16), 8);
      const plain = ctr(sectionKey(), iv, readAt(fd, base + aligned, Math.min(pad + len, end - aligned)));
      return plain.subarray(pad, pad + len);
    };
    nca.sections.push({ index: i, fsType, dataOffset, unsupported, read });
  }
  return nca;
}

// ---------------------------------------------------------------- NSP

function extractNsp(nspPath, outDir, keys, opts = {}) {
  const log = opts.log || (() => {});
  const fd = fs.openSync(nspPath, 'r');
  try {
    const file = { read: (off, len) => readAt(fd, off, len) };
    const entries = parsePfs0(file, 0);

    if (entries.some(e => /\.ncz$/i.test(e.name))) {
      throw new Error('this is a compressed NSZ; decompress it back to NSP first');
    }
    const tickets = {};
    for (const e of entries.filter(e => /\.tik$/i.test(e.name))) {
      const t = parseTicket(readAt(fd, e.offset, e.size));
      if (t) tickets[t.rightsId] = t;
    }

    const programs = [];
    for (const e of entries.filter(e => /\.nca$/i.test(e.name))) {
      const nca = openNca(fd, e.offset, keys, tickets);
      log(`  ${e.name}  ${nca.contentType}  title ${nca.titleId}`);
      if (nca.contentType === 'Program') programs.push(nca);
    }
    if (!programs.length) throw new Error('no Program NCA inside (is this a DLC-only NSP?)');

    // Pass 1: read the file tables and plan every copy, so the total is known.
    const result = [], plan = [];
    for (const nca of programs) {
      const dest = programs.length > 1 ? path.join(outDir, nca.titleId) : outDir;
      const names = { 0: 'exefs', 1: 'romfs', 2: 'logo' };
      for (const sec of nca.sections) {
        const name = names[sec.index] || `section${sec.index}`;
        if (name === 'logo') { if (!opts.logo) continue; }
        else if (opts.only && !opts.only.includes(name)) continue;
        if (sec.unsupported) {
          log(`  ! skipped ${name}: ${sec.unsupported}`);
          result.push({ name, skipped: sec.unsupported });
          continue;
        }
        const target = path.join(dest, name);
        let jobs;
        try {
          jobs = (sec.fsType === 1 ? listPfs0 : listRomfs)(sec, sec.dataOffset, target);
        } catch (err) {
          throw new Error(`${name}: ${err.message} - usually a wrong/outdated key for this game's firmware version`);
        }
        plan.push({ name, target, sec, jobs });
      }
    }

    // Pass 2: decrypt and write the files.
    const total = plan.reduce((sum, p) => sum + p.jobs.reduce((s, j) => s + j.size, 0), 0);
    let done = 0;
    const onBytes = opts.onProgress && (n => { done += n; opts.onProgress(done, total); });
    if (opts.onProgress) opts.onProgress(0, total);
    for (const p of plan) {
      for (const j of p.jobs) copyOut(p.sec, j.off, j.size, j.dest, onBytes);
      log(`  ${p.name}: ${p.jobs.length} files -> ${p.target}`);
      result.push({ name: p.name, count: p.jobs.length, path: p.target });
    }
    return result;
  } finally {
    fs.closeSync(fd);
  }
}

// ---------------------------------------------------------------- CLI

const USAGE = `Usage: node nsp-extract.js <file.nsp | folder> [more...] [options]

Options:
  -o, --out <dir>     Output folder (default: "<name>_extracted" next to each NSP)
  -k, --keys <file>   Path to prod.keys (default: ./prod.keys, next to this
                      script, or ~/.switch/prod.keys)
      --exefs         Extract only the ExeFS
      --romfs         Extract only the RomFS
      --logo          Also extract the logo partition
      --only-logo     Extract only the logo partition
  -h, --help          Show this help`;

// Synchronous stdout: this script never yields to the event loop while
// extracting, so buffered console.log would only appear at the very end.
function say(line) {
  try { fs.writeSync(1, line + '\n'); } catch { console.log(line); }
}

function main(argv) {
  const inputs = [];
  const opts = { log: say };
  let out = null, keysArg = null, gui = false;
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '-h' || a === '--help') return console.log(USAGE);
    else if (a === '--gui') gui = true;   // machine-readable progress for the GUI
    else if (a === '-o' || a === '--out') out = argv[++i];
    else if (a === '-k' || a === '--keys') keysArg = argv[++i];
    else if (a === '--exefs' || a === '--romfs') (opts.only = opts.only || []).push(a.slice(2));
    else if (a === '--logo') opts.logo = true;
    else if (a === '--only-logo') { opts.logo = true; opts.only = opts.only || []; }
    else if (a.startsWith('-')) throw new Error(`unknown option ${a}\n\n${USAGE}`);
    else inputs.push(a);
  }
  if (!inputs.length) return console.log(USAGE);

  const keysFile = findKeysFile(keysArg);
  if (!keysFile) throw new Error('prod.keys not found. Dump it from your own Switch (e.g. with Lockpick_RCM) and pass it with --keys');
  const keys = loadKeys(keysFile);

  const nsps = [];
  for (const input of inputs) {
    if (fs.statSync(input).isDirectory()) {
      for (const f of fs.readdirSync(input)) if (/\.nsp$/i.test(f)) nsps.push(path.join(input, f));
    } else nsps.push(input);
  }
  if (!nsps.length) throw new Error('no .nsp files found');

  const tty = process.stdout.isTTY;
  let last = 0;
  if (gui || tty) {
    opts.onProgress = (done, total) => {
      const now = Date.now();
      if (done < total && now - last < 100) return;
      last = now;
      if (gui) say(`@progress ${done} ${total}`);
      else process.stdout.write(`\r  ${total ? Math.floor(done / total * 100) : 100}%  ${(done / 1048576).toFixed(0)} / ${(total / 1048576).toFixed(0)} MB   ${done >= total ? '\n' : ''}`);
    };
  }

  let failed = 0;
  for (const nsp of nsps) {
    const base = path.basename(nsp).replace(/\.nsp$/i, '');
    const dest = out ? (nsps.length > 1 ? path.join(out, base) : out)
                     : path.join(path.dirname(nsp), `${base}_extracted`);
    say(`\n${path.basename(nsp)}`);
    try {
      extractNsp(nsp, dest, keys, opts);
    } catch (err) {
      failed++;
      say(`  ERROR: ${err.message}`);
    }
  }
  say(`\nDone: ${nsps.length - failed} of ${nsps.length} extracted.`);
  if (failed) process.exitCode = 1;
}

if (require.main === module) {
  try {
    main(process.argv.slice(2));
  } catch (err) {
    say(`ERROR: ${err.message}`);
    process.exitCode = 1;
  }
}

module.exports = { extractNsp, loadKeys, xts, ctr, ecb };
