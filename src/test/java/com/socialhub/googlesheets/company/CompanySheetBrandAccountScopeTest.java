package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CompanySheetBrandAccountScopeTest {
    @Test void firstActivationUsesWorkspaceScopeAndLaterSavesUseBrandScope() {
        assertNull(CompanySheetBrandAccountsController.saveScope(false,"B"));
        assertEquals("B",CompanySheetBrandAccountsController.saveScope(true,"B"));
    }

    // Optional PostgreSQL integration test; only temporary tables and rollback.
    @Test void anotherBrandsLiveAndProcessingWorkDoesNotBlockPausedBrand() throws Exception {
        String url=System.getenv("TEST_DB_URL");
        assumeTrue(url!=null && url.matches("^jdbc:postgresql://[^/?#]+/socialhub_test(?:\\?.*)?$"));
        try(var c=DriverManager.getConnection(url,System.getenv("TEST_DB_USERNAME"),System.getenv("TEST_DB_PASSWORD"))) {
            c.setAutoCommit(false);
            try(var st=c.createStatement()) {
                st.execute("CREATE TEMP TABLE company_sheet_sources(id int,workspace_id uuid,brand_name text,target_platform text,desired_enabled boolean)");
                st.execute("CREATE TEMP TABLE company_sheet_dispatch_status(source_id int,live_enabled boolean)");
                st.execute("CREATE TEMP TABLE company_sheet_dispatch_jobs(source_id int,job_id int)");
                st.execute("CREATE TEMP TABLE publishing_jobs(id int,status text)");
                UUID w=UUID.randomUUID();
                st.execute("INSERT INTO company_sheet_sources VALUES (1,'"+w+"','A','THREADS',true),(2,'"+w+"','B','THREADS',false),(3,'"+w+"','B','THREADS',false),(4,'"+w+"','B','FACEBOOK_PAGE',true)");
                st.execute("INSERT INTO company_sheet_dispatch_status VALUES (1,true),(2,false),(3,false),(4,true)");
                st.execute("INSERT INTO company_sheet_dispatch_jobs VALUES (1,1),(2,2),(4,4)");
                st.execute("INSERT INTO publishing_jobs VALUES (1,'PROCESSING'),(2,'PENDING'),(4,'PROCESSING')");
                String active=CompanySheetBrandAccountsController.ACTIVE_SQL;
                String processing=CompanySheetBrandAccountsController.PROCESSING_SQL;
                assertTrue(exists(c,active,w,null));
                assertTrue(exists(c,processing,w,null));
                assertFalse(exists(c,active,w,"B"));
                assertFalse(exists(c,processing,w,"B"));
                st.execute("UPDATE company_sheet_dispatch_status SET live_enabled=true WHERE source_id=3");
                assertTrue(exists(c,active,w,"B"));
                st.execute("UPDATE company_sheet_dispatch_status SET live_enabled=false WHERE source_id=3");
                st.execute("UPDATE publishing_jobs SET status='PROCESSING' WHERE id=2");
                assertTrue(exists(c,processing,w,"B"));
                assertFalse(exists(c,active,UUID.randomUUID(),null));
            } finally {c.rollback();}
        }
    }

    private static boolean exists(Connection c,String sql,UUID workspace,String scope) throws Exception {
        try(var ps=c.prepareStatement(sql)) {
            ps.setObject(1,workspace);ps.setString(2,scope);ps.setString(3,scope);
            try(var rs=ps.executeQuery()) {assertTrue(rs.next());return rs.getBoolean(1);}
        }
    }
}
