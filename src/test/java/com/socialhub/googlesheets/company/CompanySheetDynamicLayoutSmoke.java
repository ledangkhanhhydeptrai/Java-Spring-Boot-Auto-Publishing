package com.socialhub.googlesheets.company;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

public final class CompanySheetDynamicLayoutSmoke {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String ID="testSpreadsheet1234567890";
    private static final int GID=123,ROW=7;
    private static int count;
    private static void check(boolean condition){
        if(!condition) throw new AssertionError("check "+(count+1));
        count++;
    }
    private static void reject(Runnable runnable){
        try {runnable.run();} catch(IllegalArgumentException ex){count++;return;}
        throw new AssertionError("expected reject "+(count+1));
    }
    private static ObjectNode grid(List<String> header,List<String> row){
        var root=JSON.createObjectNode().put("spreadsheetId",ID);
        var sheet=root.putArray("sheets").addObject();
        sheet.putObject("properties").put("sheetId",GID);
        var blocks=sheet.putArray("data");
        var h=blocks.addObject().putArray("rowData").addObject().putArray("values");
        header.forEach(x->h.addObject().put("formattedValue",x));
        var d=blocks.addObject().put("startRow",ROW-1).putArray("rowData").addObject().putArray("values");
        row.forEach(x->d.addObject().put("formattedValue",x));
        return root;
    }
    private static ObjectNode cell(ObjectNode root,int block,int col){
        return (ObjectNode)root.at("/sheets/0/data/"+block+"/rowData/0/values/"+col);
    }
    private static ObjectNode orderGrid(){
        var root=JSON.createObjectNode().put("spreadsheetId",ID);
        var sheet=root.putArray("sheets").addObject();
        var props=sheet.putObject("properties").put("sheetId",GID).put("title","Lập lịch post");
        props.putObject("gridProperties").put("rowCount",1000).put("columnCount",40);
        sheet.putArray("data");
        return root;
    }
    private static ObjectNode matched(ObjectNode root,int physical,List<String> values){
        var r=((ArrayNode)root.at("/sheets/0/data")).addObject().put("startColumn",physical);
        var rows=r.putArray("rowData");
        values.forEach(x->rows.addObject().putArray("values").addObject().put("formattedValue",x));
        return r;
    }
    public static void main(String[] args) {
        List<String> header=new ArrayList<>(Collections.nCopies(40,""));
        List<String> logical=new ArrayList<>(Collections.nCopies(25,""));
        logical.set(1,"Subject"); logical.set(2,"Nội dung mẫu"); logical.set(3,"CTA");
        logical.set(5,"Topic"); logical.set(6,"Đăng"); logical.set(8,"12345"); logical.set(9,"67");
        logical.set(10,"Multiple Photos");
        logical.set(15,"https://res.cloudinary.com/demo/image/upload/a.jpg");
        logical.set(16,"https://res.cloudinary.com/demo/image/upload/b.jpg");
        List<String> physical=new ArrayList<>(Collections.nCopies(40,""));
        for(int i=0;i<25;i++){
            if(i==13)continue;
            int p=(i*7+8)%40; // deterministic permutation, crosses Z
            header.set(p,CompanySheetRows.HEADER.get(i));
            physical.set(p,logical.get(i));
        }
        var layout=CompanySheetColumnLayout.resolve(header);
        check(layout.project(physical).equals(logical));
        check(CompanySheetColumnLayout.letter(26).equals("AA"));
        check(CompanySheetColumnLayout.letter(39).equals("AN"));
        var original=CompanySheetRows.parse(ROW,logical,true);
        var moved=CompanySheetRows.parse(ROW,layout.project(physical),true);
        check(original.reason()==CompanySheetRows.Reason.ELIGIBLE);
        check(moved.equals(original));
        check(moved.fingerprint().equals(original.fingerprint()));
        var source=grid(header,physical);
        var g=CompanySheetWritebackGrid.parse(source,ID,GID,ROW);
        check(g.layout().equals(layout)&&g.row().equals(logical));
        check(g.row().get(8).equals("12345")&&g.row().get(9).equals("67"));
        check(CompanySheetWritebackGrid.parsePage(source,ID,GID,ROW,ROW).rows().equals(List.of(logical)));
        var write=JSON.valueToTree(CompanySheetWritebackGrid.writeRequest(GID,ROW,
                Map.of("G7","Hoàn thành","L7","link","M7","time"),Set.of(),layout));
        Set<Integer> expected=Set.of(layout.physical(6),layout.physical(11),layout.physical(12));
        Set<Integer> actual=new HashSet<>();
        for(JsonNode request:write.path("requests")){
            check(request.at("/updateCells/start/sheetId").asInt()==GID);
            check(request.at("/updateCells/start/rowIndex").asInt()==ROW-1);
            actual.add(request.at("/updateCells/start/columnIndex").asInt());
        }
        check(actual.equals(expected));
        check(layout.physicalCells(ROW,Map.of("L7","link")).containsKey(CompanySheetColumnLayout.letter(layout.physical(11))+ROW));
        cell(source,1,layout.physical(11)).putObject("userEnteredValue").put("formulaValue","=A1");
        var protectedGrid=CompanySheetWritebackGrid.parse(source,ID,GID,ROW);
        check(protectedGrid.unsafePublishResultFormula());
        reject(()->CompanySheetWritebackGrid.writeRequest(GID,ROW,Map.of("L7","link"),protectedGrid.formulas(),layout));
        source=grid(header,physical);
        String t=CompanySheetColumnLayout.letter(layout.physical(12)),l=CompanySheetColumnLayout.letter(layout.physical(11));
        String formula="=ARRAYFORMULA(IF(ROW("+t+":"+t+")=1,\"Thời gian đăng\",IFS("+l+":"+l+"=\"\",\"\","+t+":"+t+"<>\"\","+t+":"+t+",1*1,NOW())))";
        var time=cell(source,0,layout.physical(12));
        time.put("formattedValue","#REF!").putObject("userEnteredValue").put("formulaValue",formula);
        var fg=CompanySheetWritebackGrid.parse(source,ID,GID,ROW);
        check(fg.timeMode()==CompanySheetWritebackGrid.TimeMode.COMPANY_FORMULA);
        reject(()->CompanySheetWritebackGrid.writeRequest(GID,ROW,Map.of("M7","time"),fg.formulas(),layout));
        time.putObject("userEnteredValue").put("formulaValue","=NOW()");
        ObjectNode bad=source;
        reject(()->CompanySheetWritebackGrid.parse(bad,ID,GID,ROW));
        var missing=new ArrayList<>(header); missing.set(layout.physical(6),"");
        reject(()->CompanySheetColumnLayout.resolve(missing));
        var dup=new ArrayList<>(header); dup.set(0,"Duyệt Đăng");
        reject(()->CompanySheetColumnLayout.resolve(dup));
        var alias=new ArrayList<>(header); alias.set(layout.physical(11)," Link bài đã đăng ");
        check(CompanySheetColumnLayout.resolve(alias).equals(layout));
        var old=CompanySheetColumnLayout.legacy();check(!old.equals(layout));
        var order=orderGrid();
        matched(order,layout.physical(12),List.of("Thời gian đăng","",""));
        matched(order,layout.physical(6),List.of("Duyệt Đăng","Hoàn thành","Đăng","","Đăng"));
        matched(order,layout.physical(11),List.of("Link bài viết","actual",""));
        var prefix=CompanySheetWritebackGrid.parseOrderColumns(order,ID,GID,ROW,false,layout);
        check(prefix.size()==5);
        check(prefix.get(1).get(5).equals("actual"));
        check(CompanySheetOrderedRows.earlierUnboundApproval(prefix,ROW,Set.of())==3);
        check(CompanySheetOrderedRows.earlierUnboundApproval(prefix,ROW,Set.of(3))==5);
        reject(()->CompanySheetWritebackGrid.parseOrderColumns(order,ID,GID+1,ROW,false,layout));
        var approval=orderGrid();
        matched(approval,layout.physical(6),List.of("Duyệt Đăng","","Đăng"));
        check(CompanySheetDiscoveryRules.nextApprovedRow(
                CompanySheetWritebackGrid.parseOrderColumns(approval,ID,GID,0,true,layout),2)==3);
        // Compact layouts: optional columns may actually be deleted, not just hidden.
        var compactHeader=List.of("NỘI DUNG PHỤ","Published_URL","  NOI_DUNG_BAI_VIET  ",
                "Photo_1","Approval-status","Published at","Ghi chú nội bộ");
        var compactRow=List.of("Không phải caption","","Nội dung mẫu",
                logical.get(15),"Đăng","","Không đăng");
        var compact=CompanySheetColumnLayout.resolve(compactHeader);
        check(compact.physical(0)==-1&&compact.physical(3)==-1&&compact.physical(10)==-1);
        check(compact.physical(15)==3&&compact.physical(16)==-1&&compact.physical(9)==-1);
        var compactGrid=CompanySheetWritebackGrid.parse(grid(compactHeader,compactRow),ID,GID,ROW);
        check(compactGrid.layout().equals(compact));
        var compactParsed=CompanySheetRows.parse(ROW,compactGrid.row(),true);
        check(compactParsed.reason()==CompanySheetRows.Reason.ELIGIBLE);
        check(compactParsed.content().equals("Nội dung mẫu"));
        check(compactParsed.media().size()==1&&compactParsed.media().getFirst().sourceUrl().equals(logical.get(15)));
        check(CompanySheetWritebackGrid.parsePage(grid(compactHeader,compactRow),ID,GID,ROW,ROW).rows().equals(List.of(compactGrid.row())));
        var compactWrite=JSON.valueToTree(CompanySheetWritebackGrid.writeRequest(GID,ROW,
                Map.of("G7","Hoàn thành","L7","link","M7","time"),Set.of(),compact));
        Set<Integer> compactTargets=new HashSet<>();
        for(JsonNode request:compactWrite.path("requests")) compactTargets.add(request.at("/updateCells/start/columnIndex").asInt());
        check(compactTargets.equals(Set.of(1,4,5)));
        var legacyRow=new ArrayList<>(compactGrid.row());
        check(CompanySheetRows.parse(ROW,legacyRow,true).fingerprint().equals(compactParsed.fingerprint()));
        // Removing unused optional roles leaves the same fingerprint as the full template.
        var recreated=new ArrayList<>(CompanySheetRows.HEADER);
        check(CompanySheetRows.parse(ROW,CompanySheetColumnLayout.resolve(recreated).project(legacyRow),true)
                .fingerprint().equals(compactParsed.fingerprint()));
        // Media-less content still needs explicit type Text; never silently drop media.
        var minimal=List.of("Caption","Approval","Published URL","Published time");
        var minrow=List.of("Text example","Đăng","","");
        var minlayout=CompanySheetColumnLayout.resolve(minimal);
        check(CompanySheetRows.parse(ROW,minlayout.project(minrow),true).reason()==CompanySheetRows.Reason.MISSING_MEDIA);
        var textHeader=new ArrayList<>(minimal);textHeader.add("Post format");
        var textRow=new ArrayList<>(minrow);textRow.add("Text");
        check(CompanySheetRows.parse(ROW,CompanySheetColumnLayout.resolve(textHeader).project(textRow),true)
                .mediaType().equals("TEXT"));
        // In explicit account-mapping mode, absent account key never falls back to a random account.
        var emptyAccounts=new CompanySheetAccountMappingRules.Lookup(Map.of(),Set.of());
        check(CompanySheetAccountMappingRules.resolve(emptyAccounts,compactGrid.row().get(8),compactGrid.row().get(9)).target()==null);
        for(String required:List.of("Caption","Approval","Published URL","Published time")){
            var missingRequired=new ArrayList<>(minimal);missingRequired.remove(required);
            reject(()->CompanySheetColumnLayout.resolve(missingRequired));
        }
        var duplicated=new ArrayList<>(minimal);duplicated.add("Nội dung chính");
        reject(()->CompanySheetColumnLayout.resolve(duplicated));
        for(String unsupported:List.of("Ảnh 11","Video 2","Photo_99","Account Key 2","Link ảnh chất lượng cao","CTA 2")){
            var badHeaders=new ArrayList<>(minimal);badHeaders.add(unsupported);
            reject(()->CompanySheetColumnLayout.resolve(badHeaders));
        }
        // Alias approval/result headers work in the sparse ordered read too.
        var aliasOrder=orderGrid();
        matched(aliasOrder,5,List.of("Published at",""));
        matched(aliasOrder,4,List.of("Approval-status","","Đăng"));
        matched(aliasOrder,1,List.of("Published_URL",""));
        var aliasPrefix=CompanySheetWritebackGrid.parseOrderColumns(aliasOrder,ID,GID,ROW,false,compact);
        check(CompanySheetOrderedRows.earlierUnboundApproval(aliasPrefix,ROW,Set.of())==3);
        var aliasFormulaSource=grid(compactHeader,compactRow);
        String aliasFormula="=ARRAYFORMULA(IF(ROW(F:F)=1,\"Published at\",IFS(B:B=\"\",\"\",F:F<>\"\",F:F,1*1,NOW())))";
        cell(aliasFormulaSource,0,5).put("formattedValue","#REF!").putObject("userEnteredValue").put("formulaValue",aliasFormula);
        var af=CompanySheetWritebackGrid.parse(aliasFormulaSource,ID,GID,ROW);
        check(af.timeMode()==CompanySheetWritebackGrid.TimeMode.COMPANY_FORMULA);
        reject(()->CompanySheetWritebackGrid.writeRequest(GID,ROW,Map.of("M7","time"),af.formulas(),compact));
        cell(aliasFormulaSource,0,5).putObject("userEnteredValue").put("formulaValue",aliasFormula.replace("B:B","C:C"));
        reject(()->CompanySheetWritebackGrid.parse(aliasFormulaSource,ID,GID,ROW));
        // A1 uses an encoded quoted title, but response identity must still match gid.
        var uri=CompanySheetWritebackGoogle.readOnlyUri(ID,"Lập lịch post",List.of("1:1","7:7"),false);
        check(uri.getPath().equals("/v4/spreadsheets/"+ID));
        var request=CompanySheetWritebackGoogle.readOnlyRequest(uri,"test-only");
        check(request.method().equals("GET")&&request.bodyPublisher().isEmpty());
        check(request.headers().firstValue("Authorization").orElse("").equals("Bearer test-only"));
        check(!request.uri().toString().contains("test-only"));
        check(uri.getHost().equals("sheets.googleapis.com")&&!uri.getRawQuery().contains("getByDataFilter"));
        var query=java.net.URLDecoder.decode(uri.getRawQuery(),java.nio.charset.StandardCharsets.UTF_8);
        check(query.contains("ranges='Lập lịch post'!1:1")&&query.contains("ranges='Lập lịch post'!7:7"));
        check(query.contains("userEnteredValue")&&query.contains("effectiveValue")&&!query.contains("access_token"));
        var sparse=CompanySheetWritebackGoogle.readOnlyUri(ID,"Lập lịch post",List.of("AA1:AA","B1:B6"),true);
        var sparseQuery=java.net.URLDecoder.decode(sparse.getRawQuery(),java.nio.charset.StandardCharsets.UTF_8);
        check(sparseQuery.contains("ranges='Lập lịch post'!AA1:AA")&&sparseQuery.contains("ranges='Lập lịch post'!B1:B6"));
        check(sparseQuery.contains("formattedValue")&&!sparseQuery.contains("userEnteredValue"));
        reject(()->CompanySheetWritebackGoogle.readOnlyUri(ID,"Bad'tab",List.of("1:1"),false));
        reject(()->CompanySheetWritebackGoogle.readOnlyUri(ID,"Valid",List.of("A1:AA1&x=1"),false));
        CompanySheetWritebackGrid.validateReadSheet(order,ID,GID,"Lập lịch post");check(true);
        reject(()->CompanySheetWritebackGrid.validateReadSheet(order,ID,GID+1,"Lập lịch post"));
        reject(()->CompanySheetWritebackGrid.validateReadSheet(order,ID,GID,"Wrong tab"));
        reject(()->CompanySheetWritebackGrid.validateReadSheet(order,"anotherSpreadsheet123",GID,"Lập lịch post"));
        var wrongColumn=order.deepCopy();((ObjectNode)wrongColumn.at("/sheets/0/data/0")).put("startColumn",layout.physical(6));
        reject(()->CompanySheetWritebackGrid.parseOrderColumns(wrongColumn,ID,GID,ROW,false,layout));
        var wrongStart=order.deepCopy();((ObjectNode)wrongStart.at("/sheets/0/data/0")).put("startRow",1);
        reject(()->CompanySheetWritebackGrid.parseOrderColumns(wrongStart,ID,GID,ROW,false,layout));
        var oversized=order.deepCopy();
        var rows=(ArrayNode)oversized.at("/sheets/0/data/0/rowData");
        while(rows.size()<ROW) rows.addObject();
        reject(()->CompanySheetWritebackGrid.parseOrderColumns(oversized,ID,GID,ROW,false,layout));
        System.out.println("DYNAMIC COMPANY SHEET PASS: "+count+" checks");
    }
}
