package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import java.sql.DriverManager;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Isolated temporary schema; never touches persisted jobs. */
class CompanySheetBrandIntervalTest {
    @Test void sharedGapUsesLatestSuccessfulPartAcrossSameBrandOnly() throws Exception{
        String url=System.getenv("TEST_DB_URL");
        assumeTrue(url!=null && url.matches("^jdbc:postgresql://[^/?#]+/socialhub_test(?:\\?.*)?$"));
        try(var c=DriverManager.getConnection(url,System.getenv("TEST_DB_USERNAME"),System.getenv("TEST_DB_PASSWORD"))){
            c.setAutoCommit(false);
            try(var st=c.createStatement()){
                st.execute("CREATE TEMP TABLE company_sheet_sources(id uuid,workspace_id uuid,brand_name text,target_platform text,archived_at timestamptz,republish_root_id uuid)");
                st.execute("CREATE TEMP TABLE company_sheet_brand_intervals(workspace_id uuid,brand_name text,gap_minutes int)");
                st.execute("CREATE TEMP TABLE company_sheet_brand_publish_goals(source_id uuid,gap_seconds int,start_time time,end_time time,daily_limit int)");
                st.execute("CREATE TEMP TABLE company_sheet_dispatch_jobs(source_id uuid,source_row_number int,job_id uuid)");
                st.execute("CREATE TEMP TABLE company_sheet_draft_rows(source_id uuid,source_row_number int,post_id uuid)");
                st.execute("CREATE TEMP TABLE publishing_jobs(id uuid,post_id uuid,status text,published_at timestamptz)");
                st.execute("CREATE TEMP TABLE company_sheet_threads_parts(job_id uuid,state text,published_at timestamptz)");
                UUID w=UUID.randomUUID(), a=UUID.randomUUID(), b=UUID.randomUUID(), other=UUID.randomUUID();
                UUID job=UUID.randomUUID(), post=UUID.randomUUID(), outside=UUID.randomUUID();
                st.execute("INSERT INTO company_sheet_sources VALUES ('"+a+"','"+w+"','Brand','THREADS'),('"+b+"','"+w+"','Brand','THREADS'),('"+other+"','"+w+"','Other','THREADS')");
                st.execute("INSERT INTO company_sheet_dispatch_jobs VALUES ('"+b+"',2,'"+job+"')");
                st.execute("INSERT INTO company_sheet_draft_rows VALUES ('"+b+"',2,'"+post+"')");
                st.execute("INSERT INTO publishing_jobs VALUES ('"+job+"','"+post+"','PENDING',NULL)");
                st.execute("INSERT INTO company_sheet_threads_parts VALUES ('"+job+"','PUBLISHED',now()-interval '30 seconds')");
                st.execute("INSERT INTO company_sheet_sources VALUES ('"+outside+"','"+UUID.randomUUID()+"','Brand','THREADS')");
                try(var ps=c.prepareStatement(CompanySheetPublishCooldown.NEXT_DUE_SQL)){
                    ps.setObject(1,a);
                    try(var rs=ps.executeQuery()){assertTrue(rs.next());assertNull(rs.getObject(1));}
                    // Same physical Sheet in a new cycle still honors an old successful part.
                    st.execute("UPDATE company_sheet_sources SET archived_at=now() WHERE id='"+b+"'");
                    st.execute("UPDATE company_sheet_sources SET republish_root_id='"+b+"' WHERE id='"+a+"'");
                    try(var rs=ps.executeQuery()){assertTrue(rs.next());assertNotNull(rs.getObject(1));}
                    st.execute("UPDATE company_sheet_sources SET republish_root_id=NULL WHERE id='"+a+"'");
                    st.execute("UPDATE company_sheet_sources SET archived_at=NULL WHERE id='"+b+"'");
                    st.execute("INSERT INTO company_sheet_brand_intervals VALUES ('"+w+"','Brand',1)");
                    try(var rs=ps.executeQuery()){assertTrue(rs.next());assertNotNull(rs.getObject(1));}
                    st.execute("UPDATE company_sheet_threads_parts SET published_at=now()-interval '2 minutes'");
                    try(var rs=ps.executeQuery()){assertTrue(rs.next());assertNull(rs.getObject(1));}
                    st.execute("UPDATE company_sheet_threads_parts SET published_at=now()-interval '30 seconds'");
                    ps.setObject(1,outside);
                    try(var rs=ps.executeQuery()){assertTrue(rs.next());assertNull(rs.getObject(1));}
                    ps.setObject(1,other);
                    try(var rs=ps.executeQuery()){assertTrue(rs.next());assertNull(rs.getObject(1));}
                }
            } finally {c.rollback();}
        }
    }
}
