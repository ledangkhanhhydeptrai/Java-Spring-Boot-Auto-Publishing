# V243 Formula Header compatibility hotfix

Prerequisite: Company Formula Writeback patch already applied (V78). This is an incremental patch, not a replacement for earlier changes.

- Exact company M1 ARRAYFORMULA is recognized from userEnteredValue. The header can be verified from its literal label when formattedValue is missing or a formula error is returned. Conflicting actual labels and all other required headers remain checked. A numeric/bool header is invalid.
- The data-row M value must still be empty for publishing or a positive finite numeric result with a display value for completed formula receipts. Row overrides/errors are not accepted. No writes to M for formula-owned sheets.
- Audit falls back to an exact numeric gid read-only header request on M mismatch. Other header failures still block.
- DispatchGuard permits only the recognized formula-owned M, not formulas in G/L or unrecognized M formulas. Existing fingerprint, media, source status, authorization and quota checks remain unchanged.
- No migrations, frontend changes, or deploy-guard changes.

Validation: standalone Java 21 smoke tests using original DriveMediaPlan, GroupPublicationLink and Jackson jars extracted from backend archive: 24 header/grid checks + 13 previous receipt checks. Full Maven Java 25 and live Google response not tested here.

Run from Backend root: `mvn clean test "-Dtest=CompanySheetFormulaHeaderTest,CompanySheetFormulaTest,CompanySheetRecoveryTest"` then `mvn clean package -DskipTests`. Keep source paused. Use existing reviewed one-time formula-recovery deployment script with a new candidate checksum while receipt row 6 remains REVIEW. Do not mark receipt WRITTEN manually.
