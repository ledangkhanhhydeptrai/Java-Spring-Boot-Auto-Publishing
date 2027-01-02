package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Optional integration test, temporary tables only, no API calls or real jobs. */
class CompanySheetBrandAccountsTest {
    @Test void isolationNeverFallsBackToOtherBrandOrWorkspace() throws Exception {
        String url=System.getenv("TEST_DB_URL");
        assumeTrue(url!=null && url.matches("^jdbc:postgresql://[^/?#]+/socialhub_test(?:\\?.*)?$"));
        try(var c=DriverManager.getConnection(url,System.getenv("TEST_DB_USERNAME"),System.getenv("TEST_DB_PASSWORD"))){
            c.setAutoCommit(false);
            try(var st=c.createStatement()){
                st.execute("CREATE TEMP TABLE company_sheet_sources(id uuid,workspace_id uuid,brand_name text,target_platform text,archived_at timestamptz,republish_root_id uuid)");
                st.execute("CREATE TEMP TABLE social_accounts(id uuid,workspace_id uuid,external_account_id text)");
                st.execute("CREATE TEMP TABLE company_sheet_brand_accounts(workspace_id uuid,brand_name text,external_account_id text,PRIMARY KEY(workspace_id,external_account_id,brand_name))");
                UUID w=UUID.randomUUID(), otherW=UUID.randomUUID(), a=UUID.randomUUID(), b=UUID.randomUUID(),
                    second=UUID.randomUUID(), outside=UUID.randomUUID(), acc=UUID.randomUUID(), acc2=UUID.randomUUID(),
                    acc3=UUID.randomUUID();
                st.execute("INSERT INTO company_sheet_sources VALUES ('"+a+"','"+w+"','A','THREADS'),('"+second+"','"+w+"','A','THREADS'),('"+b+"','"+w+"','B','THREADS'),('"+outside+"','"+otherW+"','A','THREADS')");
                st.execute("INSERT INTO social_accounts VALUES ('"+acc+"','"+w+"','101'),('"+acc2+"','"+w+"','102'),('"+acc3+"','"+otherW+"','101')");
                assertTrue(allowed(c,a,acc));
                assertTrue(allowed(c,b,acc));
                st.execute("INSERT INTO company_sheet_brand_accounts VALUES ('"+w+"','A','101')");
                assertTrue(allowed(c,a,acc));
                assertTrue(allowed(c,second,acc));
                assertFalse(allowed(c,b,acc));
                assertFalse(allowed(c,b,acc2));
                assertFalse(allowed(c,a,acc2));
                assertTrue(allowed(c,outside,acc3));
                assertFalse(allowed(c,outside,acc));
                st.execute("INSERT INTO company_sheet_brand_accounts VALUES ('"+w+"','B','102')");
                assertTrue(allowed(c,b,acc2));
                assertFalse(allowed(c,a,acc2));
                st.execute("INSERT INTO company_sheet_brand_accounts VALUES ('"+w+"','B','101')");
                assertTrue(allowed(c,a,acc));
                assertTrue(allowed(c,b,acc));
                st.execute("DELETE FROM company_sheet_brand_accounts WHERE brand_name='B' AND external_account_id='101'");
                assertTrue(allowed(c,a,acc));
                assertFalse(allowed(c,b,acc));
            } finally {c.rollback();}
        }
    }
    private static boolean allowed(Connection c,UUID source,UUID account) throws Exception {
        try(var ps=c.prepareStatement("""
            SELECT EXISTS(SELECT 1 FROM social_accounts a JOIN company_sheet_sources s
              ON s.workspace_id=a.workspace_id WHERE a.id=? AND s.id=? AND
            """ + CompanySheetBrandAccounts.ALLOWED + ")")){
            ps.setObject(1,account);ps.setObject(2,source);ps.setObject(3,source);
            try(var rs=ps.executeQuery()){assertTrue(rs.next());return rs.getBoolean(1);}
        }
    }
}
