import assert from "node:assert/strict";
import { crc32, deflateSync } from "node:zlib";
import photon from "@silvia-odwyer/photon-node";
import { test } from "node:test";
import { createImageProcessor, formatDimensionNote } from "../coding-agent/js/image-normalization.mjs";
const { processImage, normalizeToolResultImages, resizeImage, convertToPng } = createImageProcessor({ photon });

const TINY_PNG_BASE64 =
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";
function jpeg(width, height) {
  const instance = new photon.PhotonImage(new Uint8Array(width * height * 4).fill(255), width, height);
  try { return Buffer.from(instance.get_bytes_jpeg(90)).toString("base64"); }
  finally { instance.free(); }
}
const TINY_JPEG = jpeg(2, 2);
const TINY_JPEG_2X1 = jpeg(2, 1);

function pngChunk(type, body) {
  const header = Buffer.alloc(8);
  header.writeUInt32BE(body.length, 0);
  header.write(type, 4, "ascii");
  const checksum = Buffer.alloc(4);
  checksum.writeUInt32BE(crc32(Buffer.concat([header.subarray(4), body])), 0);
  return Buffer.concat([header, body, checksum]);
}

function createPng(width, height) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0);
  ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8;
  ihdr[9] = 0;
  const raw = Buffer.alloc((width + 1) * height);
  for (let row = 0; row < height; row++) {
    raw.fill(row % 256, row * (width + 1) + 1, (row + 1) * (width + 1));
  }
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    pngChunk("IHDR", ihdr),
    pngChunk("IDAT", deflateSync(raw)),
    pngChunk("IEND", Buffer.alloc(0)),
  ]);
}

function readPngDimensions(base64Data) {
  const buffer = Buffer.from(base64Data, "base64");
  return { width: buffer.readUInt32BE(16), height: buffer.readUInt32BE(20) };
}

function tinyBmp() {
  const buffer = Buffer.alloc(58);
  buffer.write("BM", 0, "ascii");
  buffer.writeUInt32LE(buffer.length, 2);
  buffer.writeUInt32LE(54, 10);
  buffer.writeUInt32LE(40, 14);
  buffer.writeInt32LE(1, 18);
  buffer.writeInt32LE(1, 22);
  buffer.writeUInt16LE(1, 26);
  buffer.writeUInt16LE(24, 28);
  buffer.writeUInt32LE(0, 30);
  buffer.writeUInt32LE(4, 34);
  buffer[56] = 0xff;
  return buffer;
}

function imageBlock(bytes, mimeType) {
  return { type: "image", data: Buffer.from(bytes).toString("base64"), mimeType };
}

function app1Segment(payload) {
  const segment = Buffer.alloc(payload.length + 4);
  segment[0] = 0xff;
  segment[1] = 0xe1;
  segment.writeUInt16BE(payload.length + 2, 2);
  segment.set(payload, 4);
  return segment;
}

function jpegWithXmpBeforeOrientation() {
  const jpeg = Buffer.from(TINY_JPEG_2X1, "base64");
  const xmp = app1Segment(Buffer.from('http://ns.adobe.com/xap/1.0/\0<x:xmpmeta xmlns:x="adobe:ns:meta/"/>'));
  const orientation6 = app1Segment(Buffer.concat([
    Buffer.from("Exif\0\0"),
    Buffer.from("49492a0008000000010012010300010000000600000000000000", "hex"),
  ]));
  return Buffer.concat([jpeg.subarray(0, 2), xmp, orientation6, jpeg.subarray(2)]).toString("base64");
}

test("codec ownership stays with one host", async () => {
  assert.throws(() => createImageProcessor({ photon: {} }), /Photon image codec is required/);
  const plain = createImageProcessor();
  assert.equal(await plain.convertToPng(TINY_JPEG, "image/jpeg"), null);
  assert.equal((await convertToPng(TINY_JPEG, "image/jpeg")).mimeType, "image/png");
  assert.equal(await plain.convertToPng(TINY_JPEG, "image/jpeg"), null);
});

test("processImage converts BMP attachments with and without auto-resize", async () => {
  const bmp = tinyBmp();
  const disabled = await processImage(bmp, "image/bmp", { autoResizeImages: false });
  assert.equal(disabled.ok, true);
  assert.equal(disabled.mimeType, "image/png");
  assert.equal(disabled.hints.includes("[Image converted from image/bmp to image/png.]"), true);
  assert.equal(Buffer.from(disabled.data, "base64")[0], 0x89);

  const resized = await processImage(bmp, "image/bmp");
  assert.equal(resized.ok, true);
  assert.equal(resized.mimeType, "image/png");
  assert.equal(resized.hints.includes("[Image converted from image/bmp to image/png.]"), true);
});

test("normalizeToolResultImages matches Pi identity, resize, BMP and order cases", async () => {
  const textOnly = [{ type: "text", text: "no images here" }];
  assert.equal(await normalizeToolResultImages(textOnly), textOnly);

  const withinLimits = [
    { type: "text", text: "screenshot" },
    { type: "image", data: TINY_PNG_BASE64, mimeType: "image/png" },
  ];
  assert.equal(await normalizeToolResultImages(withinLimits), withinLimits);

  const oversized = [imageBlock(createPng(2400, 4800), "image/png")];
  const normalized = await normalizeToolResultImages(oversized);
  assert.notEqual(normalized, oversized);
  assert.equal(normalized.length, 2);
  assert.equal(normalized[0].type, "image");
  const size = readPngDimensions(normalized[0].data);
  assert.equal(size.width <= 2000, true);
  assert.equal(size.height <= 2000, true);
  assert.equal(normalized[1].type, "text");
  assert.match(normalized[1].text, /original 2400x4800/);

  const untouched = await normalizeToolResultImages(oversized, { autoResizeImages: false });
  assert.equal(untouched, oversized);

  const bmp = [imageBlock(tinyBmp(), "image/bmp")];
  const converted = await normalizeToolResultImages(bmp, { autoResizeImages: false });
  assert.notEqual(converted, bmp);
  assert.equal(converted[0].type, "image");
  assert.equal(converted[0].mimeType, "image/png");
  assert.equal(converted[1].text, "[Image converted from image/bmp to image/png.]");

  const undecodable = [{ type: "image", data: "bm90LWFuLWltYWdl", mimeType: "image/png" }];
  assert.equal(await normalizeToolResultImages(undecodable), undecodable);

  const ordered = [
    { type: "text", text: "before" },
    imageBlock(createPng(2400, 100), "image/png"),
    { type: "text", text: "after" },
  ];
  const preserved = await normalizeToolResultImages(ordered);
  assert.deepEqual(preserved.map(block => block.type), ["text", "image", "text", "text"]);
  assert.deepEqual(preserved[0], { type: "text", text: "before" });
  assert.deepEqual(preserved[3], { type: "text", text: "after" });
});

test("resizeImage and convertToPng follow Pi photon cases", async () => {
  const tiny = Buffer.from(TINY_PNG_BASE64, "base64");
  const original = Uint8Array.from(tiny);
  const kept = await resizeImage(original, "image/png", { maxWidth: 100, maxHeight: 100, maxBytes: 1024 * 1024 });
  assert.equal(kept.wasResized, false);
  assert.equal(kept.data, TINY_PNG_BASE64);
  assert.equal(original.byteLength, tiny.byteLength);
  assert.equal(original[0], tiny[0]);

  const resized = await resizeImage(createPng(100, 100), "image/png", { maxWidth: 50, maxHeight: 50, maxBytes: 1024 * 1024 });
  assert.equal(resized.wasResized, true);
  assert.equal(resized.width <= 50, true);
  assert.equal(resized.height <= 50, true);

  const jpeg = await resizeImage(Buffer.from(TINY_JPEG, "base64"), "image/jpeg", { maxWidth: 100, maxHeight: 100, maxBytes: 1024 * 1024 });
  assert.equal(jpeg.wasResized, false);
  assert.equal(jpeg.originalWidth, 2);
  assert.equal(jpeg.originalHeight, 2);

  const png = await convertToPng(TINY_PNG_BASE64, "image/png");
  assert.equal(png.data, TINY_PNG_BASE64);
  const fromJpeg = await convertToPng(TINY_JPEG, "image/jpeg");
  assert.equal(fromJpeg.mimeType, "image/png");
  assert.equal(Buffer.from(fromJpeg.data, "base64")[0], 0x89);

  const oriented = await convertToPng(jpegWithXmpBeforeOrientation(), "image/jpeg");
  const orientedPng = Buffer.from(oriented.data, "base64");
  assert.equal(orientedPng.readUInt32BE(16), 1);
  assert.equal(orientedPng.readUInt32BE(20), 2);
  assert.equal(await convertToPng(Buffer.from("not an image").toString("base64"), "image/jpeg"), null);
});

test("formatDimensionNote matches Pi resized and unchanged notes", () => {
  assert.equal(formatDimensionNote({
    data: "", mimeType: "image/png", originalWidth: 100, originalHeight: 100, width: 100, height: 100, wasResized: false,
  }), undefined);
  const note = formatDimensionNote({
    data: "", mimeType: "image/png", originalWidth: 2000, originalHeight: 1000, width: 1000, height: 500, wasResized: true,
  });
  assert.match(note, /original 2000x1000/);
  assert.match(note, /displayed at 1000x500/);
  assert.match(note, /2\.00/);
});
