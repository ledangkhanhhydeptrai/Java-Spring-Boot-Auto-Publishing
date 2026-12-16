V243 dynamic company Sheet rows / Flyway V78

Scope: Company Sheet A:Y, all three platform paths, on top of Phase 9C and the AutoMedia Hotfix. The patch removes the 10,001 physical row cap from audit, cursor, receipt preview, receipt validation and writeback. Grid size is read from the exact Google tab. It keeps 200 rows per request and skips empty/noneligible rows, including sparse Sheets. It does not infer the end from an empty page. Blank allocated rows are still scanned. Google Sheets and API limits still apply. The legacy Excel import file cap is unchanged; this company flow feeds at most 200 rows per import.

V78 only relaxes two CHECK constraints (row >= 2). No DML and no change to existing Flyway SQL. On an old truncated cycle, Discovery invalidates last_cycle_at when it begins the new uncapped scan, so the dispatch guard waits until the complete cycle; existing draft rows/mappings are retained. It does not disable the dispatch guard. No changes to media preparation, quotas, publishing cadence, duplicate prevention, frontend, or auto CD.

Build from the Backend root (pom.xml):
  mvn clean test "-Dtest=CompanySheetDiscoveryRulesTest,CompanySheetReceiptRulesTest,CompanySheetWritebackGridTest"
  mvn clean package -DskipTests

Validation here: seven changed main Java classes compiled with Java 21 against baseline dependencies and V243 AutoMedia classes; three smoke suites passed (27 + 22 + 34 = 83). Full Maven Java 25 and live migration were not run. An attempted compilation of the entire company package against older baseline binaries encountered unrelated missing V243 provider methods; targeted compilation succeeded. V78 deployer was syntax checked, and migration allowlist and constraint verification tested using fixtures/mocks, not a live database.

Deployment: pause all active Company Sheet sources; use the separate root-only socialhub-deploy-v78.py with --allow-v78 and exact local JAR SHA256. It uses the existing maintenance/idle locks, backup and preservation checks. It does not replace the installed CD scripts. If blocked, stop and inspect the log; never force Flyway repair or remove a maintenance marker. After V78 is applied, normal CD uses same-schema validation. Resume the authorized Sheet only after deployment passes; the first complete rescan may take time on a Sheet with a large allocated blank grid.
