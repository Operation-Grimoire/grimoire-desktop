import assert from "node:assert/strict";
import { test } from "node:test";
import { extensionFromUrl, imageExtension, imageFileName } from "../src/utils/saveImage.ts";

const bytes = (text) => Uint8Array.from(text, (c) => c.charCodeAt(0));

test("the extension of a saved image comes from its bytes", () => {
  assert.equal(imageExtension(Uint8Array.of(0xff, 0xd8, 0xff, 0xe0)), "jpg");
  assert.equal(imageExtension(bytes("\x89PNG\r\n")), "png");
  assert.equal(imageExtension(bytes("GIF89a")), "gif");
  assert.equal(imageExtension(bytes("RIFF\0\0\0\0WEBPVP8 ")), "webp");
  assert.equal(imageExtension(bytes("\0\0\0\x1cftypavif")), "avif");
  assert.equal(imageExtension(bytes("RIFF\0\0\0\0WAVE")), null);
  assert.equal(imageExtension(new Uint8Array()), null);
});

test("an image that cannot be read is named after its address", () => {
  assert.equal(extensionFromUrl("https://cdn.example/a.b/pic.PNG?w=800"), "png");
  assert.equal(extensionFromUrl("https://cdn.example/pic.jpeg"), "jpg");
  assert.equal(extensionFromUrl("data:image/webp;base64,AAAA"), "webp");
  assert.equal(extensionFromUrl("https://cdn.example/image?id=7.png"), null);
  assert.equal(extensionFromUrl("https://cdn.example/pic.php"), null);
});

test("the default name is valid on every desktop file system", () => {
  assert.equal(imageFileName('Chapter 1: "Sea/Sky"?', "png"), "Chapter 1 SeaSky.png");
  assert.equal(imageFileName("To be continued...", "jpg"), "To be continued.jpg");
  assert.equal(imageFileName(" ?? ", "gif"), "Grimoire image.gif");
  assert.equal(imageFileName("x".repeat(300), "jpg").length, 104);
});
