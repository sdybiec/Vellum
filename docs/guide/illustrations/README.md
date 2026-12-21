# Illustrations for the Overview and User Guide

Twenty original figures for [the guide](../README.md), in the guide's palette: ink `#2E2A24`, gold `#A6762F`, rules
`#C9A96A`, parchment `#FBF6EA`. Blue marks client-side work, amber pending state, green compatible or accepted changes,
red a conflict; every color also has a label, so none carries meaning alone.

- `svg/` holds the figures, with editable shapes and text and a title and description in each. Eight of them appear on
  the documentation site (the docs site mounts this folder; see `docs-site/mkdocs.yml`).
- `manifest.json` lists each figure's id, title, description (also its alt text in the guide), height, and where it
  sits in the guide.
- `source/make_art.py` generates `svg/` and `manifest.json`. Python 3.12 or later, standard library only.
- PNGs at 2400 px wide are embedded in the `.docx` and not kept here; generate them from the SVGs.

## Fonts

The figures use Source Sans 3 and Source Serif 4 (Adobe, SIL Open Font License). Install both before rendering PNGs.
In a browser the SVGs fall back to the page's sans-serif when the fonts are not installed; the labels still fit, a
little less exactly.

## Regenerating

From an empty working folder:

```
mkdir -p work/art/svg work/art/png
python3 path/to/source/make_art.py               # writes work/art/svg, manifest.json, then PNGs with Inkscape
```

`make_art.py` renders the PNGs with Inkscape. Without Inkscape, comment out its last three lines and render with
Chromium instead (Playwright must be installed):

```
node path/to/source/render_png.cjs work/art/svg work/art/png
```

Then copy the SVGs and `manifest.json` here, and replace the changed PNGs inside the `.docx` (Word: right-click the
picture, Change Picture). The guide's alt text is each figure's manifest description.

## Changes from the package supplied with edition 1.3

The generator reproduced the supplied SVGs byte for byte before these changes:

- 02, 04, 13: `SetAttribute` → `AttributeOperation`; 04's "target" → "element".
- 08: the list example uses `Library.stock` (`Library.books` is derived); its outcome is "Soft: both kept"; the
  column header says "Outcome (default rules)".
- 09: Alice → Ada, as in every other figure.
- 10: the "Feature branch" label sits on the branch row.
- 13: a change package holds the operations and a log message; the base version travels with the commit.
- 14: the storage labels sit inside the SDK and client boxes.
- 17: Rubric is Vellum's built-in JSON metamodel grammar, not a separate project.
- 18: metamodel conformance can also be checked by the server, per writer.
- 19: blob storage is a shared volume (`vellum.blob.dir`).
- 20: an attachment is a File node whose `blobHash` names the bytes.
- All: the font names are quoted. Unquoted, `Source Sans 3` is not a valid CSS font name, so browsers ignored it.
