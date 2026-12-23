'use strict';

const fs = require('node:fs');
const path = require('node:path');
const zlib = require('node:zlib');

// Standard CRC32 table for PNG chunks.
const CRC_TABLE = new Uint32Array(256);
for (let n = 0; n < 256; n++) {
  let c = n;
  for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
  CRC_TABLE[n] = c >>> 0;
}

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

function chunk(type, data) {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length, 0);
  const body = Buffer.concat([Buffer.from(type, 'ascii'), data]);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(body), 0);
  return Buffer.concat([len, body, crc]);
}

function encodePng(size, drawPixel) {
  const raw = Buffer.alloc(size * (size * 4 + 1));
  for (let y = 0; y < size; y++) {
    const rowStart = y * (size * 4 + 1);
    raw[rowStart] = 0; // filter: None
    for (let x = 0; x < size; x++) {
      const [r, g, b, a] = drawPixel(x, y, size);
      const off = rowStart + 1 + x * 4;
      raw[off] = r;
      raw[off + 1] = g;
      raw[off + 2] = b;
      raw[off + 3] = a;
    }
  }
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(size, 0);
  ihdr.writeUInt32BE(size, 4);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 6; // RGBA
  ihdr[10] = 0;
  ihdr[11] = 0;
  ihdr[12] = 0;

  return Buffer.concat([
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    chunk('IHDR', ihdr),
    chunk('IDAT', zlib.deflateSync(raw, { level: 9 })),
    chunk('IEND', Buffer.alloc(0))
  ]);
}

function pointInRoundedRect(nx, ny, radius) {
  const ax = Math.abs(nx);
  const ay = Math.abs(ny);
  const limit = 1 - radius;
  if (ax <= limit || ay <= limit) return ax <= 1 && ay <= 1;
  const dx = ax - limit;
  const dy = ay - limit;
  return dx * dx + dy * dy <= radius * radius;
}

function pointInShield(nx, ny, scale) {
  const x = nx / scale;
  const y = ny / scale;
  if (y < -0.78 || y > 0.85) return false;
  if (y <= 0.05) {
    // Upper shield body with slight top peak.
    const topY = -0.78 + Math.abs(x) * 0.22;
    return Math.abs(x) <= 0.72 && y >= topY;
  }
  // Lower tapered point.
  const t = (y - 0.05) / 0.80;
  const halfWidth = 0.72 * (1 - t * t);
  return Math.abs(x) <= halfWidth;
}

function distToSegment(px, py, x1, y1, x2, y2) {
  const dx = x2 - x1;
  const dy = y2 - y1;
  const lenSq = dx * dx + dy * dy;
  const t = Math.max(0, Math.min(1, ((px - x1) * dx + (py - y1) * dy) / lenSq));
  return Math.hypot(px - (x1 + t * dx), py - (y1 + t * dy));
}

function drawShieldPixel(x, y, size) {
  const nx = ((x + 0.5) / size) * 2 - 1;
  const ny = ((y + 0.5) / size) * 2 - 1;
  if (!pointInRoundedRect(nx, ny, 0.36)) return [0, 0, 0, 0];

  // Crisp slate background (#0F172A), teal shield (#0D9488), bright checkmark (#F0FDFA).
  if (pointInShield(nx, ny, 0.76)) {
    const stroke = size <= 16 ? 0.14 : 0.095;
    const d1 = distToSegment(nx, ny, -0.24, 0.03, -0.05, 0.22);
    const d2 = distToSegment(nx, ny, -0.05, 0.22, 0.28, -0.18);
    if (Math.min(d1, d2) <= stroke) return [240, 253, 250, 255];
    return [13, 148, 136, 255];
  }
  return [15, 23, 42, 255];
}

function encodeIco(pngEntries) {
  // Standard Windows ICO directory wrapping raw PNG frames (supported on Vista through Win11).
  const count = pngEntries.length;
  const header = Buffer.alloc(6);
  header.writeUInt16LE(0, 0); // reserved
  header.writeUInt16LE(1, 2); // type: ICO
  header.writeUInt16LE(count, 4);

  const dir = Buffer.alloc(count * 16);
  let offset = 6 + count * 16;
  pngEntries.forEach(({ size, png }, i) => {
    const pos = i * 16;
    dir[pos] = size >= 256 ? 0 : size;
    dir[pos + 1] = size >= 256 ? 0 : size;
    dir[pos + 2] = 0;
    dir[pos + 3] = 0;
    dir.writeUInt16LE(1, pos + 4); // planes
    dir.writeUInt16LE(32, pos + 6); // bpp
    dir.writeUInt32LE(png.length, pos + 8);
    dir.writeUInt32LE(offset, pos + 12);
    offset += png.length;
  });

  return Buffer.concat([header, dir, ...pngEntries.map((e) => e.png)]);
}

function generateIcons(outDir, icoPath) {
  fs.mkdirSync(outDir, { recursive: true });
  const sizes = [16, 48, 128];
  const targetIco = icoPath || path.join(path.resolve(outDir, '..', '..'), 'app', 'focusguard.ico');
  const existingPngs = sizes.map((s) => path.join(outDir, `icon-${s}.png`));
  if (existingPngs.every((p) => fs.existsSync(p)) && fs.existsSync(targetIco)) {
    return [...existingPngs, targetIco];
  }
  const customAsset = path.join(path.resolve(outDir, '..', '..'), 'assets', 'icon.jpg');
  if (fs.existsSync(customAsset) && existingPngs.every((p) => fs.existsSync(p))) {
    const pngEntries = sizes.map((size) => ({
      size,
      png: fs.readFileSync(path.join(outDir, `icon-${size}.png`))
    }));
    fs.mkdirSync(path.dirname(targetIco), { recursive: true });
    fs.writeFileSync(targetIco, encodeIco(pngEntries));
    return [...existingPngs, targetIco];
  }
  const pngEntries = [];
  for (const size of sizes) {
    const png = encodePng(size, drawShieldPixel);
    const file = path.join(outDir, `icon-${size}.png`);
    fs.writeFileSync(file, png);
    pngEntries.push({ size, png });
  }
  fs.mkdirSync(path.dirname(targetIco), { recursive: true });
  fs.writeFileSync(targetIco, encodeIco(pngEntries));
  return [...sizes.map((s) => path.join(outDir, `icon-${s}.png`)), targetIco];
}

if (require.main === module) {
  const outDir = process.argv[2]
    ? path.resolve(process.argv[2])
    : path.join(__dirname, '..', 'extension', 'icons');
  const icoPath = process.argv[3] ? path.resolve(process.argv[3]) : undefined;
  const files = generateIcons(outDir, icoPath);
  console.log('Generated icons:', files.join(', '));
}

module.exports = { generateIcons, encodeIco };
