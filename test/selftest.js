// Self-test: builds synthetic NSPs with random keys (both title-key and
// standard crypto), extracts them, and checks the files round-trip.
'use strict';
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const assert = require('assert');
const { extractNsp, xts, ctr, ecb } = require('../nsp-extract.js');

const pad = (buf, n) => Buffer.concat([buf, Buffer.alloc((n - (buf.length % n)) % n)]);
const u32 = v => { const b = Buffer.alloc(4); b.writeUInt32LE(v >>> 0); return b; };
const u64 = v => { const b = Buffer.alloc(8); b.writeBigUInt64LE(BigInt(v)); return b; };
const NONE = 0xFFFFFFFF;

function buildPfs0(files) {
  const names = [], entries = [];
  let strOff = 0, dataOff = 0;
  for (const [name, data] of files) {
    entries.push(Buffer.concat([u64(dataOff), u64(data.length), u32(strOff), u32(0)]));
    names.push(Buffer.from(name + '\0'));
    strOff += name.length + 1;
    dataOff += data.length;
  }
  const strings = pad(Buffer.concat(names), 0x10);
  return Buffer.concat([Buffer.from('PFS0'), u32(files.length), u32(strings.length), u32(0),
    ...entries, strings, ...files.map(f => f[1])]);
}

// Fixed layout: /a.txt, /second.bin, /sub/b.bin, /sub/deep/c.dat
function buildRomfs(f) {
  const name = s => pad(Buffer.from(s), 4);
  const dir = (parent, sibling, child, file, n) =>
    Buffer.concat([u32(parent), u32(sibling), u32(child), u32(file), u32(NONE), u32(n.length), name(n)]);
  const file = (parent, sibling, off, size, n) =>
    Buffer.concat([u32(parent), u32(sibling), u64(off), u64(size), u32(NONE), u32(n.length), name(n)]);

  const data = [], offs = {};
  let pos = 0;
  for (const k of ['a.txt', 'second.bin', 'b.bin', 'c.dat']) {
    offs[k] = pos;
    const p = pad(f[k], 0x10);
    data.push(p);
    pos += p.length;
  }
  // dir offsets: root 0x00 (0x18), sub 0x18 (0x1C), deep 0x34
  const dirs = Buffer.concat([
    dir(0, NONE, 0x18, 0, ''),
    dir(0, NONE, 0x34, 0x54, 'sub'),
    dir(0x18, NONE, NONE, 0x7C, 'deep'),
  ]);
  // file offsets: a.txt 0x00 (0x28), second.bin 0x28 (0x2C), b.bin 0x54 (0x28), c.dat 0x7C
  const files = Buffer.concat([
    file(0, 0x28, offs['a.txt'], f['a.txt'].length, 'a.txt'),
    file(0, NONE, offs['second.bin'], f['second.bin'].length, 'second.bin'),
    file(0x18, NONE, offs['b.bin'], f['b.bin'].length, 'b.bin'),
    file(0x34, NONE, offs['c.dat'], f['c.dat'].length, 'c.dat'),
  ]);
  const dirOff = 0x50, fileOff = dirOff + dirs.length, dataOff = (fileOff + files.length + 0xF) & ~0xF;
  const header = Buffer.concat([u64(0x50), u64(dirOff), u64(0), u64(dirOff), u64(dirs.length),
    u64(fileOff), u64(0), u64(fileOff), u64(files.length), u64(dataOff)]);
  return Buffer.concat([pad(Buffer.concat([header, dirs, files]), 0x10), ...data]);
}

function buildNca({ headerKey, sectionKey, rightsId, keyArea, exefs, romfs }) {
  const hdr = Buffer.alloc(0xC00);
  hdr.write('NCA3', 0x200, 'latin1');
  hdr[0x205] = 0;            // Program
  hdr[0x220] = 5;            // key generation 5 -> master key 04
  hdr.writeBigUInt64LE(0x0100AAAABBBB0000n, 0x210);
  if (rightsId) rightsId.copy(hdr, 0x230);
  if (keyArea) keyArea.copy(hdr, 0x300);

  const bodies = [
    { fsType: 1, hashType: 2, dataOff: 0x200, raw: pad(Buffer.concat([Buffer.alloc(0x200), exefs]), 0x200) },
    { fsType: 0, hashType: 3, dataOff: 0x400, raw: pad(Buffer.concat([Buffer.alloc(0x400), romfs]), 0x200) },
  ];
  const parts = [];
  let pos = 0xC00;
  bodies.forEach((b, i) => {
    hdr.writeUInt32LE(pos / 0x200, 0x240 + i * 0x10);
    hdr.writeUInt32LE((pos + b.raw.length) / 0x200, 0x244 + i * 0x10);
    const fh = hdr.subarray(0x400 + i * 0x200, 0x600 + i * 0x200);
    fh.writeUInt16LE(2, 0);
    fh[2] = b.fsType; fh[3] = b.hashType; fh[4] = 3;
    if (b.hashType === 2) fh.writeBigUInt64LE(BigInt(b.dataOff), 0x40);
    else { fh.write('IVFC', 8, 'latin1'); fh.writeBigUInt64LE(BigInt(b.dataOff), 0x90); }
    const ctrLow = crypto.randomBytes(8);
    ctrLow.copy(fh, 0x140);
    const iv = Buffer.alloc(16);
    Buffer.from(ctrLow).reverse().copy(iv, 0);
    iv.writeBigUInt64BE(BigInt(pos / 16), 8);
    parts.push(ctr(sectionKey, iv, b.raw));
    pos += b.raw.length;
  });
  return Buffer.concat([xts(headerKey, hdr, 0, true), ...parts]);
}

function makeSample(useTitleKey, bigSize = 5 * 1024 * 1024 + 7) {
  const headerKey = crypto.randomBytes(32), kek = crypto.randomBytes(16), sectionKey = crypto.randomBytes(16);
  const exeFiles = { main: crypto.randomBytes(70001), 'main.npdm': crypto.randomBytes(900), rtld: crypto.randomBytes(33) };
  const romFiles = { 'a.txt': Buffer.from('hello romfs'), 'second.bin': crypto.randomBytes(bigSize),
    'b.bin': crypto.randomBytes(12345), 'c.dat': Buffer.alloc(0) };
  const nca = { headerKey, sectionKey, exefs: buildPfs0(Object.entries(exeFiles)), romfs: buildRomfs(romFiles) };
  const nspFiles = [];
  const keys = { header_key: headerKey };

  if (useTitleKey) {
    nca.rightsId = crypto.randomBytes(16);
    const tik = Buffer.alloc(0x2C0);
    tik.writeUInt32LE(0x10004, 0);
    ecb(kek, sectionKey, true).copy(tik, 0x180);
    nca.rightsId.copy(tik, 0x2A0);
    nspFiles.push([nca.rightsId.toString('hex') + '.tik', tik]);
    keys.titlekek_04 = kek;
  } else {
    const area = crypto.randomBytes(0x40);
    sectionKey.copy(area, 0x20);
    nca.keyArea = ecb(kek, area, true);
    keys.key_area_key_application_04 = kek;
  }
  nspFiles.push(['0123456789abcdef0123456789abcdef.nca', buildNca(nca)]);
  return { nsp: buildPfs0(nspFiles), keys, exeFiles, romFiles };
}

function run(useTitleKey) {
  const { nsp, keys, exeFiles, romFiles } = makeSample(useTitleKey);
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'nsptest-'));
  try {
    const nspPath = path.join(tmp, 'test.nsp');
    fs.writeFileSync(nspPath, nsp);
    const out = path.join(tmp, 'out');
    let last = null;
    extractNsp(nspPath, out, keys, { onProgress: (done, total) => { last = [done, total]; } });
    const expected = [...Object.values(exeFiles), ...Object.values(romFiles)].reduce((s, b) => s + b.length, 0);
    assert.deepStrictEqual(last, [expected, expected], 'progress reaches the exact total');
    for (const [n, d] of Object.entries(exeFiles)) assert(fs.readFileSync(path.join(out, 'exefs', n)).equals(d), `exefs/${n}`);
    const where = { 'a.txt': '', 'second.bin': '', 'b.bin': 'sub', 'c.dat': 'sub/deep' };
    for (const [n, d] of Object.entries(romFiles)) assert(fs.readFileSync(path.join(out, 'romfs', where[n], n)).equals(d), `romfs/${n}`);

    // A wrong key must fail loudly rather than write garbage.
    const bad = { ...keys, header_key: crypto.randomBytes(32) };
    assert.throws(() => extractNsp(nspPath, path.join(tmp, 'bad'), bad), /header_key/);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
  console.log(`ok - ${useTitleKey ? 'title-key (ticket)' : 'standard (key area)'} crypto`);
}

// "node selftest.js --make-sample <dir>" writes a fake sample.nsp + prod.keys
// (random data, random keys) for trying the GUI without a real dump.
const at = process.argv.indexOf('--make-sample');
if (at !== -1) {
  const dir = process.argv[at + 1];
  const { nsp, keys } = makeSample(true);
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(dir, 'sample.nsp'), nsp);
  fs.writeFileSync(path.join(dir, 'prod.keys'),
    Object.entries(keys).map(([k, v]) => `${k} = ${v.toString('hex')}`).join('\n') + '\n');
  console.log(`sample written to ${dir}`);
} else if (process.argv.includes('--make-fixtures')) {
  // Small fake NSPs + expected SHA-256 lists for the Android unit test.
  const dir = process.argv[process.argv.indexOf('--make-fixtures') + 1];
  fs.mkdirSync(dir, { recursive: true });
  const where = { 'a.txt': 'romfs/', 'second.bin': 'romfs/', 'b.bin': 'romfs/sub/', 'c.dat': 'romfs/sub/deep/' };
  const sha = b => crypto.createHash('sha256').update(b).digest('hex');
  for (const [prefix, useTitleKey] of [['titlekey', true], ['standard', false]]) {
    const { nsp, keys, exeFiles, romFiles } = makeSample(useTitleKey, 1024 * 1024 + 7);
    fs.writeFileSync(path.join(dir, `${prefix}.nsp`), nsp);
    fs.writeFileSync(path.join(dir, `${prefix}.keys`),
      Object.entries(keys).map(([k, v]) => `${k} = ${v.toString('hex')}`).join('\n') + '\n');
    const lines = [
      ...Object.entries(exeFiles).map(([n, d]) => `${sha(d)}  exefs/${n}`),
      ...Object.entries(romFiles).map(([n, d]) => `${sha(d)}  ${where[n]}${n}`),
    ];
    fs.writeFileSync(path.join(dir, `${prefix}.txt`), lines.join('\n') + '\n');
  }
  console.log(`fixtures written to ${dir}`);
} else {
  run(true);
  run(false);
  console.log('all self-tests passed');
}
