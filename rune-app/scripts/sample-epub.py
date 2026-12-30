"""Generate a small, synthetic EPUB 3 for the isolated sidecar integration test."""
import sys
from base64 import b64decode
from zipfile import ZipFile

with ZipFile(sys.argv[1], "w") as book:
    book.writestr("mimetype", "application/epub+zip")
    book.writestr("META-INF/container.xml", """<?xml version="1.0"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
<rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>""")
    book.writestr("book.opf", """<package version="3.0" unique-identifier="id" xmlns="http://www.idpf.org/2007/opf">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="id">urn:uuid:cd1030e3-55de-4a08-a05c-78deddae0842</dc:identifier>
<dc:title>The Glass Harbor</dc:title><dc:creator>A. Reader</dc:creator><dc:language>en</dc:language>
<meta property="dcterms:modified">2025-01-01T00:00:00Z</meta></metadata>
<manifest><item id="nav" properties="nav" href="nav.xhtml" media-type="application/xhtml+xml"/>
<item id="art" href="art.png" media-type="image/png"/>
<item id="one" href="one.xhtml" media-type="application/xhtml+xml"/>
<item id="two" href="two.xhtml" media-type="application/xhtml+xml"/></manifest>
<spine><itemref idref="one"/><itemref idref="two"/></spine></package>""")
    book.writestr("nav.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>Contents</title></head><body><nav epub:type="toc"><ol>
<li><a href="one.xhtml">One</a></li><li><a href="two.xhtml">Two</a></li>
</ol></nav></body></html>""")
    book.writestr("art.png", b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="))
    for chapter in ("one", "two"):
        body = "".join(f"<p>Lantern {n} lit the <em>harbor</em> in chapter {chapter}. The tide was turning.</p>" for n in range(100))
        book.writestr(f"{chapter}.xhtml", f"""<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>{chapter}</title></head><body><h1>{chapter}</h1>{body}<img src="art.png" alt="Lantern"/></body></html>""")
