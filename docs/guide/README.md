# Vellum Overview and User Guide

[`Vellum-Overview-and-User-Guide.docx`](Vellum-Overview-and-User-Guide.docx) is the illustrated overview and user guide:
what Vellum is, how to build and run it, the Workbench, the Java and browser SDKs, Sapwood, large models, deployment and
troubleshooting, in one Word document. It is written for readers who want the whole picture in one place; the
[documentation site](https://sdybiec.github.io/Vellum/) and [the documentation index](../README.md) are the reference.

**Edition 1.4, for Vellum 1.2.0.** Its repository links are pinned to the v1.2.0 tag commit (`ef59707e`).

Edition 1.4 corrects edition 1.3 (written against 1.1.2) after its claims and figures were checked against the code.
The corrections that changed meaning:

- The workbench launcher is `vellum-workbench`, not `Vellum`.
- Real-time Updates is on by default; the guide told readers to enable it, which turns it off.
- No operation is called `SetAttribute`: the class is `AttributeOperation`. Three figures and a caption said otherwise.
- Two adds to one list are a soft conflict by default (both kept), not "policy-dependent"; and the figure's
  `Library.books` is a derived feature, so the example now uses `Library.stock`.
- "What is new" listed 1.1.0 and 1.1.1 features as new in 1.1.2. It now lists 1.2.0's: commit times on history entries
  and version summaries, and string values over 64 KB.
- In 1.2.0 the Sapwood binding records string, integer, boolean, enum and data-type values only; the other Ecore scalar
  types and `EDate` follow in the next release.

The npm commands name 1.2.0. If npm lists only 1.1.2, use that: the browser client did not change in 1.2.0, so the
1.1.2 packages work against a 1.2.0 server.

## Editing it

Edit the `.docx` in Word or LibreOffice and export a PDF from it when one is wanted. The PDF is not kept here: the
contents table carries page numbers, and they are right only for the layout the guide was set in.

The figures are generated, not drawn: see [illustrations/](illustrations/README.md). Change a figure in
`illustrations/source/make_art.py`, regenerate the SVGs and PNGs, and replace the PNG in the `.docx`. Eight of the
SVGs also appear on the documentation site, served from `illustrations/svg/`, so a fix there reaches both.
