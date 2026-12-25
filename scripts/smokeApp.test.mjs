import assert from "node:assert/strict";
import { test } from "node:test";
import {
  auditJavaProcessEnv,
  auditJavaProcessMaps,
  findDuplicateJreLibs,
  isUnderDir,
  normalizePosixPath,
  parseProcEnviron,
} from "./smoke-app.mjs";

test("normalizePosixPath and isUnderDir match whole segments and handle double slashes", () => {
  assert.equal(normalizePosixPath("/tmp/.mount_Grimoi123//usr/lib/"), "/tmp/.mount_Grimoi123/usr/lib");
  assert.equal(normalizePosixPath("/tmp/a/b/../c"), "/tmp/a/c");
  assert.equal(normalizePosixPath("relative/path"), null);

  assert.equal(isUnderDir("/tmp/appdir//usr/lib/gio/modules", "/tmp/appdir"), true);
  assert.equal(isUnderDir("/tmp/appdir", "/tmp/appdir/"), true);
  assert.equal(isUnderDir("/tmp/appdir-other/usr/lib", "/tmp/appdir"), false);
  assert.equal(isUnderDir("/usr/lib", "/"), false);
});

test("findDuplicateJreLibs catches duplicate JRE shared libraries in AppImage usr/lib", () => {
  const usrLib = ["libgtk-3.so.0", "libjvm.so", "libnet.so", "libwebkit2gtk-4.1.so.0", "libjli.so"];
  const jreLibs = ["libjvm.so", "libnet.so", "libnio.so", "libjli.so", "libjava.so"];
  assert.deepEqual(findDuplicateJreLibs(usrLib, jreLibs), ["libjli.so", "libjvm.so", "libnet.so"]);
  assert.deepEqual(findDuplicateJreLibs(["libgtk-3.so.0", "libwebkit2gtk-4.1.so.0"], jreLibs), []);
});

test("auditJavaProcessEnv flags APPDIR-polluted LD_LIBRARY_PATH and GIO_MODULE_DIR", () => {
  const appDir = "/tmp/appimage_extracted_abc";
  const polluted = parseProcEnviron(
    Buffer.from(
      `APPDIR=${appDir}\0LD_LIBRARY_PATH=${appDir}/usr/lib/:${appDir}/usr/lib/x86_64-linux-gnu/:\0GIO_MODULE_DIR=${appDir}//usr/lib/gio/modules\0`,
    ),
  );
  const errors = auditJavaProcessEnv(polluted, appDir);
  assert.equal(errors.length, 2);
  assert.match(errors[0], /LD_LIBRARY_PATH/);
  assert.match(errors[1], /GIO_MODULE_DIR/);

  const clean = parseProcEnviron(
    Buffer.from(`APPDIR=${appDir}\0LD_LIBRARY_PATH=/opt/custom/lib\0PATH=/usr/bin\0`),
  );
  assert.deepEqual(auditJavaProcessEnv(clean, appDir), []);

  // OpenJDK's libjli.so prepends its own jre/lib* dirs when the host had a custom LD_LIBRARY_PATH.
  const jliReexec = parseProcEnviron(
    Buffer.from(
      `APPDIR=${appDir}\0LD_LIBRARY_PATH=${appDir}/usr/lib/Grimoire/jre/lib/server:${appDir}/usr/lib/Grimoire/jre/lib:${appDir}/usr/lib/Grimoire/jre/../lib:/opt/custom/lib\0`,
    ),
  );
  assert.deepEqual(auditJavaProcessEnv(jliReexec, appDir), []);
});

test("auditJavaProcessMaps catches dual libnet.so and shadowed AppDir/usr/lib JRE libraries", () => {
  const appDir = "/tmp/appimage_extracted_abc";
  const brokenMaps = [
    `7f000000-7f001000 r-xp 00000000 00:00 1 ${appDir}/usr/lib/libjli.so`,
    `7f002000-7f003000 r-xp 00000000 00:00 2 ${appDir}/usr/lib/libnet.so`,
    `7f004000-7f005000 r-xp 00000000 00:00 3 ${appDir}/usr/lib/Grimoire/jre/lib/libnet.so`,
    `7f006000-7f007000 r-xp 00000000 00:00 4 ${appDir}/usr/lib/Grimoire/jre/lib/libnio.so`,
  ].join("\n");
  const errors = auditJavaProcessMaps(brokenMaps, appDir);
  assert.equal(errors.length, 2);
  assert.match(errors[0], /shadowed JRE libraries/);
  assert.match(errors[1], /multiple copies of libnet\.so/);

  const cleanMaps = [
    `7f000000-7f001000 r-xp 00000000 00:00 1 ${appDir}/usr/lib/Grimoire/jre/lib/libjli.so`,
    `7f002000-7f003000 r-xp 00000000 00:00 2 ${appDir}/usr/lib/Grimoire/jre/lib/libnet.so`,
    `7f004000-7f005000 r-xp 00000000 00:00 3 ${appDir}/usr/lib/Grimoire/jre/lib/libnio.so`,
    `7f006000-7f007000 r-xp 00000000 00:00 4 ${appDir}/usr/lib/Grimoire/jre/lib/server/libjvm.so`,
  ].join("\n");
  assert.deepEqual(auditJavaProcessMaps(cleanMaps, appDir), []);
});
