#!/usr/bin/env node
/**
 * Pure-Node PNG helper for the launcher icons.
 *
 * The build must not depend on native image binaries (sharp/canvas) or on an
 * extra npm install, so this decodes the PWA icons, box-resamples them to the
 * Android densities and re-encodes them with zlib. Only non-interlaced 8-bit
 * PNGs are needed here: the repository's icon-512.png / icon-192.png are RGB
 * truecolour, and the writer always emits RGBA.
 */
import { deflateSync, inflateSync } from 'node:zlib';

const SIGNATURE = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);

const CRC_TABLE = (() => {
  const table = new Int32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c;
  }
  return table;
})();

function crc32(buffer) {
  let c = 0xffffffff;
  for (let i = 0; i < buffer.length; i++) c = CRC_TABLE[(c ^ buffer[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

function chunk(type, data) {
  const length = Buffer.alloc(4);
  length.writeUInt32BE(data.length, 0);
  const typeBuffer = Buffer.from(type, 'ascii');
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(Buffer.concat([typeBuffer, data])), 0);
  return Buffer.concat([length, typeBuffer, data, crc]);
}

function paeth(a, b, c) {
  const p = a + b - c;
  const pa = Math.abs(p - a);
  const pb = Math.abs(p - b);
  const pc = Math.abs(p - c);
  if (pa <= pb && pa <= pc) return a;
  if (pb <= pc) return b;
  return c;
}

/** @returns {{width:number,height:number,data:Uint8Array}} RGBA pixels. */
export function decodePng(buffer) {
  if (!buffer.subarray(0, 8).equals(SIGNATURE)) throw new Error('not a PNG');

  let offset = 8;
  let width = 0;
  let height = 0;
  let bitDepth = 0;
  let colorType = 0;
  let interlace = 0;
  const idat = [];

  while (offset < buffer.length) {
    const length = buffer.readUInt32BE(offset);
    const type = buffer.toString('ascii', offset + 4, offset + 8);
    const data = buffer.subarray(offset + 8, offset + 8 + length);
    offset += 12 + length;

    if (type === 'IHDR') {
      width = data.readUInt32BE(0);
      height = data.readUInt32BE(4);
      bitDepth = data[8];
      colorType = data[9];
      interlace = data[12];
    } else if (type === 'IDAT') {
      idat.push(data);
    } else if (type === 'IEND') {
      break;
    }
  }

  if (bitDepth !== 8 || interlace !== 0) {
    throw new Error('unsupported PNG (bit depth ' + bitDepth + ', interlace ' + interlace + ')');
  }

  const channels = colorType === 6 ? 4 : colorType === 2 ? 3 : colorType === 0 ? 1 : 0;
  if (!channels) throw new Error('unsupported PNG colour type ' + colorType);

  const raw = inflateSync(Buffer.concat(idat));
  const stride = width * channels;
  const pixels = new Uint8Array(width * height * 4);
  let previous = new Uint8Array(stride);
  let cursor = 0;

  for (let y = 0; y < height; y++) {
    const filter = raw[cursor++];
    const line = raw.subarray(cursor, cursor + stride);
    cursor += stride;
    const out = new Uint8Array(stride);

    for (let x = 0; x < stride; x++) {
      const a = x >= channels ? out[x - channels] : 0;
      const b = previous[x];
      const c = x >= channels ? previous[x - channels] : 0;
      let value = line[x];
      if (filter === 1) value += a;
      else if (filter === 2) value += b;
      else if (filter === 3) value += (a + b) >> 1;
      else if (filter === 4) value += paeth(a, b, c);
      out[x] = value & 0xff;
    }

    for (let x = 0; x < width; x++) {
      const source = x * channels;
      const target = (y * width + x) * 4;
      if (channels === 1) {
        const grey = out[source];
        pixels[target] = grey;
        pixels[target + 1] = grey;
        pixels[target + 2] = grey;
        pixels[target + 3] = 255;
      } else {
        pixels[target] = out[source];
        pixels[target + 1] = out[source + 1];
        pixels[target + 2] = out[source + 2];
        pixels[target + 3] = channels === 4 ? out[source + 3] : 255;
      }
    }
    previous = out;
  }

  return { width, height, data: pixels };
}

/** @returns {Buffer} a PNG file for the RGBA pixels. */
export function encodePng(image) {
  const { width, height, data } = image;
  const stride = width * 4;
  const raw = Buffer.alloc((stride + 1) * height);

  for (let y = 0; y < height; y++) {
    raw[y * (stride + 1)] = 0;
    Buffer.from(data.buffer, data.byteOffset + y * stride, stride).copy(raw, y * (stride + 1) + 1);
  }

  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header[8] = 8;
  header[9] = 6;
  header[10] = 0;
  header[11] = 0;
  header[12] = 0;

  return Buffer.concat([
    SIGNATURE,
    chunk('IHDR', header),
    chunk('IDAT', deflateSync(raw, { level: 9 })),
    chunk('IEND', Buffer.alloc(0))
  ]);
}

/** Area-average downscale / bilinear upscale into a square RGBA canvas. */
export function resizeSquare(image, size) {
  const { width, height, data } = image;
  const out = new Uint8Array(size * size * 4);

  for (let y = 0; y < size; y++) {
    const y0 = (y * height) / size;
    const y1 = ((y + 1) * height) / size;
    const sy0 = Math.floor(y0);
    const sy1 = Math.max(sy0 + 1, Math.ceil(y1));

    for (let x = 0; x < size; x++) {
      const x0 = (x * width) / size;
      const x1 = ((x + 1) * width) / size;
      const sx0 = Math.floor(x0);
      const sx1 = Math.max(sx0 + 1, Math.ceil(x1));

      let r = 0;
      let g = 0;
      let b = 0;
      let a = 0;
      let count = 0;

      for (let sy = sy0; sy < sy1 && sy < height; sy++) {
        for (let sx = sx0; sx < sx1 && sx < width; sx++) {
          const index = (sy * width + sx) * 4;
          const alpha = data[index + 3] / 255;
          r += data[index] * alpha;
          g += data[index + 1] * alpha;
          b += data[index + 2] * alpha;
          a += data[index + 3];
          count++;
        }
      }

      const target = (y * size + x) * 4;
      if (!count) continue;
      const alphaSum = a / 255;
      out[target] = alphaSum > 0 ? Math.round(r / alphaSum) : 0;
      out[target + 1] = alphaSum > 0 ? Math.round(g / alphaSum) : 0;
      out[target + 2] = alphaSum > 0 ? Math.round(b / alphaSum) : 0;
      out[target + 3] = Math.round(a / count);
    }
  }

  return { width: size, height: size, data: out };
}

/** Place a square image in the middle of a transparent square canvas. */
export function padSquare(image, canvasSize, contentSize) {
  const out = new Uint8Array(canvasSize * canvasSize * 4);
  const offset = Math.round((canvasSize - contentSize) / 2);

  for (let y = 0; y < contentSize; y++) {
    for (let x = 0; x < contentSize; x++) {
      const from = (y * image.width + x) * 4;
      const to = ((y + offset) * canvasSize + (x + offset)) * 4;
      out[to] = image.data[from];
      out[to + 1] = image.data[from + 1];
      out[to + 2] = image.data[from + 2];
      out[to + 3] = image.data[from + 3];
    }
  }

  return { width: canvasSize, height: canvasSize, data: out };
}

/** Circular alpha mask for the legacy round launcher icon. */
export function roundMask(image) {
  const { width, height, data } = image;
  const out = new Uint8Array(data);
  const cx = width / 2;
  const cy = height / 2;
  const radius = Math.min(width, height) / 2 - 0.5;

  for (let y = 0; y < height; y++) {
    for (let x = 0; x < width; x++) {
      const dx = x + 0.5 - cx;
      const dy = y + 0.5 - cy;
      const distance = Math.sqrt(dx * dx + dy * dy);
      const index = (y * width + x) * 4;
      if (distance > radius) {
        out[index + 3] = 0;
      } else if (distance > radius - 1.5) {
        out[index + 3] = Math.round(out[index + 3] * (radius - distance + 1.5) / 1.5);
      }
    }
  }

  return { width, height, data: out };
}
