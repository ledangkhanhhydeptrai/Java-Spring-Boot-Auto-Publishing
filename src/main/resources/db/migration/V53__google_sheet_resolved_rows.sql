-- Derive a one-to-one mapping without changing the physical Excel source row.
-- Like H/I writeback: exact unique content, same workspace and enabled import link.
-- Fanpage callers must still validate live Sheet content, Topic, media, date and links.
CREATE VIEW google_sheet_resolved_rows AS
WITH linked_rows AS (
    SELECT l.connection_id, l.workspace_id, e.id AS import_id,
           r.id AS excel_row_id, r.source_row_number AS excel_row_number,
           r.post_id, p.content,
           COUNT(*) OVER (PARTITION BY l.connection_id,l.workspace_id,p.content) AS matches
    FROM google_sheet_import_links l
    JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
    JOIN excel_import_rows r ON r.import_id=e.id
    JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
    WHERE l.enabled AND p.content IS NOT NULL AND btrim(p.content) <> ''
), sheet_rows AS (
    SELECT s.connection_id, s.source_row_number AS sheet_row_number, s.content,
           COUNT(*) OVER (PARTITION BY s.connection_id,s.content) AS matches
    FROM google_sheet_staged_rows s
    WHERE s.present_in_sheet AND s.content IS NOT NULL AND btrim(s.content) <> ''
)
SELECT r.connection_id,r.workspace_id,r.import_id,r.excel_row_id,r.excel_row_number,
       r.post_id,s.sheet_row_number
FROM linked_rows r JOIN sheet_rows s ON s.connection_id=r.connection_id AND s.content=r.content
WHERE r.matches=1 AND s.matches=1 AND s.sheet_row_number BETWEEN 2 AND 10001;
