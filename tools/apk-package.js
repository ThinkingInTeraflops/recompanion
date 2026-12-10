// Reads an APK's package name over HTTP without downloading the whole file.
// An APK is a zip: we fetch the zip directory from the end of the file, then
// only the few kilobytes holding AndroidManifest.xml, and parse its binary XML.
'use strict';
const zlib = require('zlib');

async function fetchRange(url, start, end) {
  const res = await fetch(url, { headers: { Range: `bytes=${start}-${end}`, 'User-Agent': 'catalog-builder' } });
  if (res.status !== 206) throw new Error(`server did not honour a range request (HTTP ${res.status})`);
  return Buffer.from(await res.arrayBuffer());
}

// Android binary XML: return the "package" attribute of the root <manifest> tag.
function packageFromManifest(buf) {
  if (buf.readUInt16LE(0) !== 0x0003) throw new Error('AndroidManifest.xml is not binary XML');
  let strings = null;
  for (let pos = buf.readUInt16LE(2); pos + 8 <= buf.length;) {
    const type = buf.readUInt16LE(pos), headerSize = buf.readUInt16LE(pos + 2), size = buf.readUInt32LE(pos + 4);
    if (size < 8) break;
    if (type === 0x0001) {
      const count = buf.readUInt32LE(pos + 8), utf8 = (buf.readUInt32LE(pos + 16) & 0x100) !== 0;
      const dataStart = pos + buf.readUInt32LE(pos + 20);
      const offsets = pos + headerSize;   // fixed copy: `pos` moves on before strings() is called
      strings = i => {
        let p = dataStart + buf.readUInt32LE(offsets + i * 4);
        if (utf8) {
          if (buf[p] & 0x80) p += 2; else p += 1;                 // length in characters
          let len = buf[p++];
          if (len & 0x80) len = ((len & 0x7f) << 8) | buf[p++];   // length in bytes
          return buf.toString('utf8', p, p + len);
        }
        let len = buf.readUInt16LE(p); p += 2;
        if (len & 0x8000) { len = ((len & 0x7fff) << 16) | buf.readUInt16LE(p); p += 2; }
        return buf.toString('utf16le', p, p + len * 2);
      };
      if (count === 0) throw new Error('empty string pool');
    } else if (type === 0x0102) {
      if (!strings) throw new Error('tag before string pool');
      const body = pos + headerSize;
      if (strings(buf.readUInt32LE(body + 4)) !== 'manifest') throw new Error('root tag is not <manifest>');
      const attrStart = body + buf.readUInt16LE(body + 8), attrSize = buf.readUInt16LE(body + 10), attrCount = buf.readUInt16LE(body + 12);
      for (let i = 0; i < attrCount; i++) {
        const a = attrStart + i * attrSize;
        if (strings(buf.readUInt32LE(a + 4)) !== 'package') continue;
        const raw = buf.readUInt32LE(a + 8);
        const index = raw !== 0xFFFFFFFF ? raw : buf.readUInt32LE(a + 16);
        return strings(index);
      }
      throw new Error('<manifest> has no package attribute');
    }
    pos += size;
  }
  throw new Error('no <manifest> tag found');
}

async function apkPackageName(url, size) {
  // End-of-central-directory record sits in the last 64 KB.
  const tailStart = Math.max(0, size - 65557);
  const tail = await fetchRange(url, tailStart, size - 1);
  let eocd = -1;
  for (let i = tail.length - 22; i >= 0; i--) {
    if (tail.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
  }
  if (eocd < 0) throw new Error('not a zip file');
  const cdSize = tail.readUInt32LE(eocd + 12), cdOffset = tail.readUInt32LE(eocd + 16);
  if (cdOffset === 0xFFFFFFFF) throw new Error('zip64 APKs are not supported');
  const cd = cdOffset >= tailStart ? tail.subarray(cdOffset - tailStart, cdOffset - tailStart + cdSize)
                                   : await fetchRange(url, cdOffset, cdOffset + cdSize - 1);

  for (let p = 0; p + 46 <= cd.length && cd.readUInt32LE(p) === 0x02014b50;) {
    const method = cd.readUInt16LE(p + 10), compSize = cd.readUInt32LE(p + 20);
    const nameLen = cd.readUInt16LE(p + 28), extraLen = cd.readUInt16LE(p + 30), commentLen = cd.readUInt16LE(p + 32);
    const localOffset = cd.readUInt32LE(p + 42);
    if (cd.toString('utf8', p + 46, p + 46 + nameLen) === 'AndroidManifest.xml') {
      // The local header's extra field can differ from the directory's, so over-fetch a little.
      const local = await fetchRange(url, localOffset, Math.min(size - 1, localOffset + 30 + nameLen + 4096 + compSize));
      if (local.readUInt32LE(0) !== 0x04034b50) throw new Error('bad local zip header');
      const dataStart = 30 + local.readUInt16LE(26) + local.readUInt16LE(28);
      const data = local.subarray(dataStart, dataStart + compSize);
      return packageFromManifest(method === 8 ? zlib.inflateRawSync(data) : data);
    }
    p += 46 + nameLen + extraLen + commentLen;
  }
  throw new Error('AndroidManifest.xml not found in the APK');
}

module.exports = { apkPackageName, packageFromManifest };
