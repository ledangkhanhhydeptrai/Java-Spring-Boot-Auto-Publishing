package com.socialhub.googlesheets.company;

import com.socialhub.media.drive.DriveMediaPlan;
import com.socialhub.media.drive.DriveThreadsImportRules;
import com.socialhub.threads.CompanyThreadsLongText;
import java.util.*;

/** No publishing, database mutation, or provider calls. Only a previously
 * unclaimed Threads draft can enter the refresh path. */
final class CompanySheetDraftRefreshRules {
    private CompanySheetDraftRefreshRules() {}

    static boolean changed(CompanySheetDispatchGuard.Row old,CompanySheetRows.Row current) {
        return old.number()==current.rowNumber()
                && (!CompanySheetDraftRules.matchesFingerprint(current,old.fingerprint(),true)
                    || current.topic().isBlank() && old.subject()!=null && !old.subject().equals(current.subject()));
    }

    static boolean valid(CompanySheetRows.Row current) {
        return current.reason()==CompanySheetRows.Reason.ELIGIBLE && current.fingerprint()!=null
                && current.content().length()<=32767 && current.topic().length()<=255
                && CompanySheetDraftRules.mediaCell(current).length()<=32767
                && (current.content().isEmpty() || CompanyThreadsLongText.supported(current.content()));
    }

    static boolean canRefresh(CompanySheetDispatchGuard.Row old,CompanySheetRows.Row current,boolean unsafe) {
        return "THREADS".equals(old.platform()) && !unsafe && valid(current) && changed(old,current);
    }

    static List<DriveThreadsImportRules.Asset> directAssets(CompanySheetRows.Row row) {
        List<DriveThreadsImportRules.Asset> out=new ArrayList<>();
        for (var item:row.media()) {
            var source=DriveMediaPlan.parse(item.sourceUrl());
            if (source.id()!=null || !Objects.equals(source.type(),item.expectedType()))
                throw CompanySheetDispatchGuard.conflict("SOURCE_CHANGED_OR_INVALID");
            out.add(new DriveThreadsImportRules.Asset(item.sourceUrl(),source.url(),source.type(),null,out.size()+1));
        }
        return out.isEmpty()?List.of():DriveThreadsImportRules.validate(out,CompanySheetDraftRules.explicitType(row),true);
    }

    static boolean assetsMatch(CompanySheetRows.Row row,List<DriveThreadsImportRules.Asset> assets) {
        if (!CompanySheetDraftRules.matchesStoredMedia(row,assets.stream().map(DriveThreadsImportRules.Asset::sourceUrl).toList(),
                assets.stream().map(DriveThreadsImportRules.Asset::type).toList())) return false;
        for(int i=0;i<assets.size();i++){
            var asset=assets.get(i);
            if(asset.sourceOrdinal()!=i+1 || asset.publicUrl()==null || asset.publicUrl().isBlank())return false;
            var src=DriveMediaPlan.parse(asset.sourceUrl());
            if(src.id()!=null ? asset.mappingKey()==null : asset.mappingKey()!=null || !src.url().equals(asset.publicUrl()))return false;
        }
        return true;
    }
}
