# Golden PDF Completeness Fixtures

The PDFs in `headings/`, `scanned/`, `tables/` and `mixed/` are stable byte fixtures for
`GoldenPdfValidationTest`. They verify the PHASE-04 contract rather than provider output text:

- every born-digital, scanned and mixed PDF is submitted to MinerU once as a complete document;
- PDFBox is used only for expected page count and missing/failed-page rendering;
- MinerU-reported blank pages become `EMPTY_CONFIRMED` without page-LLM fan-out;
- only an omitted or explicitly failed page invokes the existing page LLM once;
- a global MinerU failure or remaining page failure aborts the complete document.

Provider markdown is intentionally stubbed in this deterministic suite, so the retired
native/visual-route snapshots are no longer authorities. Real MinerU output and retrieval quality
are evaluated by the production-ingestion evaluation owned by PHASE-05.

Run the golden contracts explicitly from `chatagent/`:

```powershell
.\mvnw.cmd -q -pl bootstrap -am "-Dtest=GoldenPdfValidationTest" "-Dgroups=golden" "-Dsurefire.excludedGroups=" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

Keep each fixture below 5 MB and avoid embedding secrets or private documents.
