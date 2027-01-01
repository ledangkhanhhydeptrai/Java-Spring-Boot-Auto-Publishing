package com.socialhub.googlesheets.company;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.socialhub.googlesheets.company.CompanySheetRows.Reason.*;
import static com.socialhub.googlesheets.company.CompanySheetDraftRules.Decision.*;

/** Deterministic ordered-head and shared due-queue decisions; no live network. */
public final class CompanySheetOrderedApprovalRecoverySmoke {
    private static void check(boolean value,String message) {
        if(!value) throw new AssertionError(message);
    }
    private static CompanySheetDraftService.Preview preview(CompanySheetDraftService.Finding... findings) {
        return new CompanySheetDraftService.Preview(UUID.randomUUID(),48,48,49,false,List.of(),null,0,
                List.of(findings),"test",true,false,"THREADS",List.of());
    }
    private static CompanySheetDraftService.Finding finding(CompanySheetDraftRules.Decision d, CompanySheetRows.Reason r) {
        return new CompanySheetDraftService.Finding(48,d,r,"TEXT",null);
    }
    /** Exercise the real dispatcher entry point with deterministic database and Sheet boundaries. */
    private static void discoveryBoundary() {
        UUID w=UUID.randomUUID(), a=UUID.randomUUID(), b=UUID.randomUUID(), actor=UUID.randomUUID();
        class Db extends JdbcTemplate {
            final Map<UUID,Integer> heads=new HashMap<>();
            int writes;
            @Override public <T> T queryForObject(String sql,Class<T> type,Object... args) {
                check(sql.contains("d.actor_user_id=?") && sql.contains("d.next_row<?"),"scoped head lookup");
                check(w.equals(args[1]) && actor.equals(args[2]),"authorized scope");
                Integer head=heads.get(args[0]);
                return type.cast(head!=null && head<(Integer)args[3]);
            }
            @Override public int update(String sql,Object... args) {
                check(sql.contains("d.lease_until IS NULL OR d.lease_until<=now()"),"active lease protected");
                check(sql.contains("d.consecutive_errors=0"),"error state protected");
                check(sql.contains("greatest(d.next_due_at,now())"),"backoff preserved");
                check(w.equals(args[2]) && actor.equals(args[3]),"scoped write");
                heads.put((UUID)args[1],(Integer)args[0]); writes++; return 1;
            }
        }
        class Sources extends CompanySheetSourceService {
            int reads;
            Sources(){super(null,null);}
            @Override Integer earlierUnboundApproval(UUID workspace,UUID source,int row,Set<Integer> bound) {
                check(w.equals(workspace),"workspace scoped sheet read"); reads++;
                return source.equals(a)?48:null;
            }
        }
        var db=new Db(); var sources=new Sources();
        var discovery=new CompanySheetDiscoveryService(db,null,sources,null,null,null,true,true,"api");
        try {
            check(discovery.waitForEarlierApproval(w,a,actor,49,Set.of()),"A waits for exact head");
            check(db.heads.get(a)==48 && db.writes==1 && sources.reads==1,"persist exact row");
            check(discovery.waitForEarlierApproval(w,a,actor,49,Set.of()),"A stays blocked");
            check(db.writes==1 && sources.reads==1,"no repeated prefix read");
            check(!discovery.waitForEarlierApproval(w,b,actor,49,Set.of()),"B not blocked by A");
            check(!db.heads.containsKey(b) && sources.reads==2,"independent source");
            check(!discovery.waitForEarlierApproval(w,b,actor,2,Set.of()),"first row requires no prefix");
            check(sources.reads==2,"first row zero extra reads");
        } finally { discovery.destroy(); }
    }
    public static void main(String[] args) {
        discoveryBoundary();
        check(CompanySheetAuditService.scanEnd(48,1000,true)==48,"targeted audit exactly one row");
        check(CompanySheetAuditService.scanEnd(48,1000,false)==247,"manual/full audit remains 200 rows");
        check(CompanySheetDiscoveryRules.orderedHead("WAIT_ORDER_HEAD"),"persist head");
        check(CompanySheetDiscoveryRules.orderedHead("WAIT_ORDER_HEAD_QUOTA"),"head survives quota");
        check(!CompanySheetDiscoveryRules.orderedHead("WAIT_GOOGLE_READ_QUOTA"),"normal scan remains normal");
        check(CompanySheetDiscoveryRules.keepOrderedHead(preview(finding(READY,ELIGIBLE)),0),"approved unimported");
        check(CompanySheetDiscoveryRules.keepOrderedHead(preview(finding(DUPLICATE_CONTENT,ELIGIBLE)),0),"duplicate must not authorize overtake");
        check(CompanySheetDiscoveryRules.keepOrderedHead(preview(finding(NOT_ELIGIBLE,MISSING_MEDIA)),0),"invalid media remains head");
        check(CompanySheetDiscoveryRules.keepOrderedHead(preview(finding(NO_ACCOUNT,ELIGIBLE)),0),"no account remains head");
        check(!CompanySheetDiscoveryRules.keepOrderedHead(preview(finding(READY,ELIGIBLE)),1),"imported head advances");
        check(!CompanySheetDiscoveryRules.keepOrderedHead(preview(finding(ALREADY_IMPORTED,ELIGIBLE)),0),"existing binding stays with dispatch guard");
        check(!CompanySheetDiscoveryRules.keepOrderedHead(preview(finding(NOT_ELIGIBLE,NOT_APPROVED)),0),"revoked approval re-evaluate prefix");
        check(!CompanySheetDiscoveryRules.keepOrderedHead(preview(finding(NOT_ELIGIBLE,EXISTING_LINK)),0),"existing result");
        check(!CompanySheetDiscoveryRules.keepOrderedHead(preview(finding(NOT_ELIGIBLE,EXISTING_PUBLISH_TIME)),0),"existing time");
        check(!CompanySheetDiscoveryRules.keepOrderedHead(preview(),0),"cleared row");
        check(CompanySheetDiscoveryRules.seekNextApproval(preview(finding(NOT_ELIGIBLE,NOT_APPROVED))),"skip sparse unapproved pages via live G");
        check(!CompanySheetDiscoveryRules.seekNextApproval(preview(finding(ALREADY_IMPORTED,ELIGIBLE))),"avoid extra G read when page already has approvals");
        check(!CompanySheetDiscoveryRules.seekNextApproval(preview(finding(NOT_ELIGIBLE,MISSING_MEDIA))),"avoid redundant G read on invalid approval");
        check(CompanySheetDiscoveryRules.readDelay(60)==61,"quota deadline margin");
        check(CompanySheetDiscoveryRules.readDelay(30)==31,"503 deadline margin");
        check(CompanySheetDiagnostics.dispatchWait("WAIT_ORDER_HEAD_QUOTA",2,false).equals("WAIT_ORDER_HEAD_QUOTA"),"quota is visible");
        check(CompanySheetDiagnostics.dispatchWait("WAIT_GOOGLE_READ_QUOTA",0,false).equals("WAIT_GOOGLE_READ_QUOTA"),"normal wait visible");
        check(CompanySheetDiagnostics.dispatchWait("AUTH_REQUIRED",2,false).equals("AUTH_REQUIRED"),"auth remains strict");
        var pool = new CompanySheetScalePilot(false,1,false,true);
        check(pool.batch(List.of("brand-A","brand-B"), x->UUID.randomUUID(), x->"THREADS").equals(List.of("brand-A")),"shared pool remains serial");
        check(pool.batch(List.of("brand-B"), x->UUID.randomUUID(), x->"THREADS").equals(List.of("brand-B")),"next due brand independently selected");
        System.out.println("V114.9 ORDERED APPROVAL, QUOTA DEADLINE AND SERIAL SELECTION SMOKE PASS");
    }
}
