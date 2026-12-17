#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
OUT_DIR="$PROJECT_ROOT/_site"

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"

cp "$SCRIPT_DIR/index.html" "$OUT_DIR/"
cp "$SCRIPT_DIR/404.html" "$OUT_DIR/"
cp "$SCRIPT_DIR/style.css" "$OUT_DIR/"
cp "$SCRIPT_DIR/copy.js" "$OUT_DIR/"
cp "$SCRIPT_DIR/search.js" "$OUT_DIR/"
cp "$SCRIPT_DIR/favicon.svg" "$OUT_DIR/"
cp "$SCRIPT_DIR/robots.txt" "$OUT_DIR/"
# IndexNow key file: proves the pings sent after a deploy (pages.yml) come from this site.
cp "$SCRIPT_DIR/indexnow-key.txt" "$OUT_DIR/"
cp "$SCRIPT_DIR/_headers" "$OUT_DIR/"
cp "$SCRIPT_DIR/og.png" "$OUT_DIR/"

if [ -f "$SCRIPT_DIR/screenshot.png" ]; then
  cp "$SCRIPT_DIR/screenshot.png" "$OUT_DIR/"
fi

# Diagrams and site images
if [ -d "$SCRIPT_DIR/img" ]; then
  mkdir -p "$OUT_DIR/img"
  cp -R "$SCRIPT_DIR"/img/. "$OUT_DIR/img/"
fi

# Vendored player + font subset
mkdir -p "$OUT_DIR/vendor"
cp -R "$SCRIPT_DIR"/vendor/. "$OUT_DIR/vendor/"

# Casts: copy at stable names, referenced directly from index.html. No content
# hashing and no separate manifest: those introduced a cache-desync bug where a
# long-cached casts.js pointed at hashed files that a redeploy had deleted,
# 404ing the player. Stable names never 404; ETag revalidation (short max-age)
# propagates retakes on its own.
mkdir -p "$OUT_DIR/casts"
for c in "$SCRIPT_DIR"/demo/*-web.cast; do
  cp "$c" "$OUT_DIR/casts/$(basename "$c" -web.cast).cast"
done

# The JSON Schemas editors read for isx's YAML files, at stable addresses (design/templates.md "A schema for editors")
mkdir -p "$OUT_DIR/schema"
cp "$SCRIPT_DIR"/schema/*.json "$OUT_DIR/schema/"

# The docs pages: README.md at /docs, every docs/*.md at /docs/<name>, every docs/guides/*.md at
# /guides/<name> (with a /guides index once there are SECTION_FROM guides), and the sitemap and
# llms-full.txt that list them (site/render.js)
MARKED=$(mktemp -d)
trap 'rm -rf "$MARKED"' EXIT
npm install --silent --no-save --prefix "$MARKED" marked@18.1.1 >/dev/null
NODE_PATH="$MARKED/node_modules" node "$SCRIPT_DIR/render.js" "$PROJECT_ROOT" "$OUT_DIR"

# Fingerprint the addresses of the stylesheet and of copy.js. The pages are revalidated on every
# visit, but the isx.run zone lets browsers keep these for hours, so without this a returning
# visitor gets new HTML with an old stylesheet (seen after the terminal-frame change).
# (Node rather than sed -i and sha256sum, which differ or are missing on macOS.)
OUT_DIR="$OUT_DIR" node -e '
  const fs = require("fs"), path = require("path"), out = process.env.OUT_DIR;
  const hash = f => require("crypto").createHash("sha256")
    .update(fs.readFileSync(path.join(out, f))).digest("hex").slice(0, 10);
  const css = hash("style.css"), js = hash("copy.js"), search = hash("search.js"), idx = hash("search-index.json");
  const imgDir = path.join(out, "img");
  const imgs = fs.existsSync(imgDir)
    ? fs.readdirSync(imgDir).map(f => [
        new RegExp(`(\\/?img\\/${f.replace(/[.*+?^${}()|[\\]\\\\]/g, "\\\\$&")})(?=["\\s])`, "g"),
        `$1?v=${hash(path.join("img", f))}`
      ])
    : [];
  for (const f of fs.readdirSync(out, { recursive: true }).filter(f => f.endsWith(".html"))) {
    const p = path.join(out, f);
    let html = fs.readFileSync(p, "utf8")
      .replace(/href="(\/?)style\.css"/g, `href="$1style.css?v=${css}"`)
      .replace(/src="(\/?)copy\.js"/g, `src="$1copy.js?v=${js}"`)
      .replace(/src="(\/?)search\.js"/g, `src="$1search.js?v=${search}"`)
      .replace(/data-search-index="(\/?)search-index\.json"/g, `data-search-index="$1search-index.json?v=${idx}"`);
    for (const [re, rep] of imgs) html = html.replace(re, rep);
    fs.writeFileSync(p, html);
  }
'

# llms.txt (https://llmstxt.org): a map of the site for AI tools
cp "$SCRIPT_DIR/llms.txt" "$OUT_DIR/"

echo "Site built at $OUT_DIR"
