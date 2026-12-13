# puts the voice page inside the worker so it's one file you can paste into cloudflare.
# the page is cut into short lines, because the cloudflare editor freezes on very long ones.
import json, pathlib
root = pathlib.Path(__file__).parent
src = (root / "src/worker.js").read_text()
page = (root.parent / "plugin/src/main/resources/web/index.html").read_text()
assert src.count('"__PAGE__"') == 1
size = 150
parts = [json.dumps(page[i:i + size]) for i in range(0, len(page), size)]
joined = "[\n  " + ",\n  ".join(parts) + "\n].join(\"\")"
out = src.replace('"__PAGE__"', joined)
# the font-face lines from the voice page, so the main site uses the same fonts
fonts = "".join(l for l in page.splitlines() if l.startswith("@font-face"))
assert fonts.count("@font-face") == 3 and out.count('"__FONTS__"') == 1
fparts = [json.dumps(fonts[i:i + size]) for i in range(0, len(fonts), size)]
out = out.replace('"__FONTS__"', "[\n  " + ",\n  ".join(fparts) + "\n].join(\"\")")
(root / "dist").mkdir(exist_ok=True)
(root / "dist/worker.js").write_text(out)
(root / "dist/worker.mjs").write_text(out)   # same file, for the tests
longest = max(len(l) for l in out.splitlines())
print("built dist/worker.js", len(out), "bytes,", out.count("\n") + 1, "lines, longest line", longest)
