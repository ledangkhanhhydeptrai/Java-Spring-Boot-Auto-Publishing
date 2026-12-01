-- Next Flyway version. Preserve all historical Run rows and job memberships.
-- Same physical Page overlap is still rejected by the transaction-serialized scope check.
CREATE UNIQUE INDEX IF NOT EXISTS ux_fanpage_pilot_one_enabled_per_connection
  ON fanpage_pilot_control(connection_id) WHERE enabled;
DO $$
DECLARE idx record;
BEGIN
  FOR idx IN
    SELECT ns.nspname, ic.relname
      FROM pg_index i JOIN pg_class ic ON ic.oid=i.indexrelid
      JOIN pg_namespace ns ON ns.oid=ic.relnamespace
      WHERE i.indrelid='fanpage_pilot_control'::regclass AND i.indisunique
        AND i.indnkeyatts=1 AND i.indpred IS NOT NULL
        AND regexp_replace(pg_get_expr(i.indpred,i.indrelid),'[[:space:]()]','','g') IN ('enabled','enabled=true','true=enabled')
        AND regexp_replace(pg_get_indexdef(i.indexrelid,1,true),'[[:space:]()]','','g') IN ('enabled','true','1','1::integer','true::boolean')
        AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid=i.indexrelid)
  LOOP
    RAISE NOTICE 'Replacing global single-enabled index %.% with per-connection constraint',idx.nspname,idx.relname;
    EXECUTE format('DROP INDEX %I.%I',idx.nspname,idx.relname);
  END LOOP;
END $$;
