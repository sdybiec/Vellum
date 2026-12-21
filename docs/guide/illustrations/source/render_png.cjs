// Renders every SVG in a folder to a 2400-px-wide PNG with Chromium, for the Word guide.
// An alternative to make_art.py's Inkscape step, for a machine with Playwright but no Inkscape.
//
//   node render_png.cjs <svg-dir> <png-dir>
//
// Install Source Sans 3 and Source Serif 4 first (see ../README.md). The script refuses rather than
// render with a fallback font, because a fallback changes text widths and labels can overflow their boxes.
const { chromium } = require('playwright');
const fs = require('fs');
const path = require('path');

const [svgDir, pngDir] = process.argv.slice(2);
if (!svgDir || !pngDir) {
  console.error('usage: node render_png.cjs <svg-dir> <png-dir>');
  process.exit(2);
}

(async () => {
  const browser = await chromium.launch();
  const page = await browser.newPage({ deviceScaleFactor: 2 }); // the SVGs are 1200 wide
  for (const name of fs.readdirSync(svgDir).filter((f) => f.endsWith('.svg')).sort()) {
    const svg = fs.readFileSync(path.join(svgDir, name), 'utf8');
    const width = +svg.match(/width="(\d+)"/)[1];
    const height = +svg.match(/height="(\d+)"/)[1];
    await page.setViewportSize({ width, height });
    await page.setContent(`<!doctype html><style>html,body{margin:0}</style>${svg}`);
    const missing = await page.evaluate(() => {
      // A font that is not installed falls back, so the two probes measure the same width.
      const probe = (family) => {
        const c = document.createElement('canvas').getContext('2d');
        c.font = `40px ${family}, monospace`;
        return c.measureText('Vellum model operations').width;
      };
      const mono = probe('monospace');
      return ["'Source Sans 3'", "'Source Serif 4'"].filter((f) => probe(f) === mono);
    });
    if (missing.length) throw new Error(`font(s) not installed: ${missing.join(', ')}`);
    await page.locator('svg').screenshot({ path: path.join(pngDir, name.replace(/\.svg$/, '.png')) });
  }
  await browser.close();
})().catch((e) => {
  console.error(e.message);
  process.exit(1);
});
