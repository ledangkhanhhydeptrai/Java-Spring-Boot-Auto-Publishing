package com.socialhub.googlesheets.company;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;
import java.util.*;

public final class CompanySheetFormulaHeaderSmoke {
    private static final String FORMULA="=ARRAYFORMULA(if(row(M:M)=1,\"Thời gian đăng\",IFS(L:L=\"\",\"\",M:M<>\"\",M:M,1*1,Now())))";
    private static final String ID="testSpreadsheet1234567890", URL="https://www.threads.com/@example/post/Example";
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static int checks;
    private static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
    private static void rejected(Runnable r){boolean failed=false;try{r.run();}catch(IllegalArgumentException ex){failed=true;}check(failed);}
    private static ObjectNode response(String formula,String header,String time){
        var root=MAPPER.createObjectNode(); root.put("spreadsheetId",ID);
        var sheet=root.putArray("sheets").addObject();sheet.putObject("properties").put("sheetId",123);
        var grids=sheet.putArray("data");
        var h=grids.addObject().put("startRow",0).putArray("rowData").addObject().putArray("values");
        for(int i=0;i<25;i++){
            var cell=h.addObject();cell.put("formattedValue",i==12?header:CompanySheetRows.HEADER.get(i));
            if(i==12&&formula!=null)cell.putObject("userEnteredValue").put("formulaValue",formula);
        }
        var cells=grids.addObject().put("startRow",5).putArray("rowData").addObject().putArray("values");
        for(int i=0;i<25;i++)cells.addObject().put("formattedValue","");
        ((ObjectNode)cells.get(2)).put("formattedValue","Approved");
        ((ObjectNode)cells.get(6)).put("formattedValue","Đăng");
        ((ObjectNode)cells.get(10)).put("formattedValue","VIDEO");
        ((ObjectNode)cells.get(14)).put("formattedValue","https://res.cloudinary.com/demo/video/upload/test.mp4");
        ((ObjectNode)cells.get(12)).put("formattedValue",time);
        if(!time.isBlank())((ObjectNode)cells.get(12)).putObject("effectiveValue").put("numberValue",46367.3426);
        return root;
    }
    private static ObjectNode cell(ObjectNode root,int grid,int col){return (ObjectNode)root.at("/sheets/0/data/"+grid+"/rowData/0/values/"+col);}
    private static CompanySheetWritebackGrid.Grid grid(ObjectNode r){return CompanySheetWritebackGrid.parse(r,ID,123,6);}
    private static boolean valid(ObjectNode r){CompanySheetRows.validateHeader(grid(r).header());return true;}
    public static void main(String[] args){
        checks=0;
        check(valid(response(FORMULA,"Thời gian đăng","")));
        var missing=response(FORMULA,"","");cell(missing,0,12).remove("formattedValue");
        cell(missing,0,12).putObject("effectiveValue").put("stringValue","Thời gian đăng");check(valid(missing));
        check(valid(response(FORMULA,"#REF!","")));
        var error=response(FORMULA,"#REF!","");cell(error,0,12).putObject("effectiveValue").putObject("errorValue").put("type","REF");check(valid(error));
        check(!grid(error).unsafePublishResultFormula());
        check(grid(error).formulas().contains(12));
        rejected(()->CompanySheetWritebackGrid.writeRequest(123,6,Map.of("M6","invalid"),grid(error).formulas()));
        check(CompanySheetWritebackGrid.writeRequest(123,6,Map.of("G6","Hoàn thành","L6",URL),grid(error).formulas()).containsKey("requests"));
        var other=response(FORMULA,"wrong","");rejected(()->valid(other));
        var wrongEffective=response(FORMULA,"Thời gian đăng","");cell(wrongEffective,0,12).putObject("effectiveValue").put("stringValue","wrong");rejected(()->valid(wrongEffective));
        var wrongFormula=response("=NOW()","#REF!","");rejected(()->valid(wrongFormula));check(grid(wrongFormula).unsafePublishResultFormula());
        var wrongG=response(FORMULA,"#REF!","");cell(wrongG,0,6).put("formattedValue","wrong");rejected(()->valid(wrongG));
        var override=response(FORMULA,"#REF!","");cell(override,1,12).putObject("userEnteredValue").put("stringValue","manual");check(grid(override).unsafePublishResultFormula());
        var rowError=response(FORMULA,"#REF!","");cell(rowError,1,12).putObject("effectiveValue").putObject("errorValue").put("type","REF");check(grid(rowError).unsafePublishResultFormula());
        var hiddenTime=response(FORMULA,"#REF!","");cell(hiddenTime,1,12).putObject("effectiveValue").put("numberValue",46367.3426);check(grid(hiddenTime).unsafePublishResultFormula());
        var linkFormula=response(FORMULA,"#REF!","");cell(linkFormula,1,11).putObject("userEnteredValue").put("formulaValue","=A1");check(grid(linkFormula).unsafePublishResultFormula());
        var ordinary=response(null,"Thời gian đăng","");check(valid(ordinary));check(!grid(ordinary).unsafePublishResultFormula());
        var badLiteral=response(null,"#REF!","");rejected(()->valid(badLiteral));
        var noData=error.deepCopy();((com.fasterxml.jackson.databind.node.ArrayNode)noData.at("/sheets/0/data")).remove(1);
        CompanySheetRows.validateHeader(CompanySheetWritebackGrid.parseHeader(noData,ID,123));check(true);
        rejected(()->CompanySheetWritebackGrid.parseHeader(noData,ID,124));
        var done=response(FORMULA,"#REF!","11/12/2026 08:13:22");
        var fp=CompanySheetRows.parse(6,grid(error).row()).fingerprint();check(fp!=null);
        cell(done,1,6).put("formattedValue","Hoàn thành");cell(done,1,11).put("formattedValue",URL);
        var result=grid(done);CompanySheetRows.validateHeader(result.header());
        check(CompanySheetReceiptRules.planFormulaTime("THREADS",6,fp,result.row(),"123",URL,OffsetDateTime.parse("2026-12-11T22:06:10+07:00"),null,result.timeReady()).state()==CompanySheetReceiptRules.State.ALREADY_WRITTEN);
        System.out.println("FORMULA HEADER SMOKE PASS: "+checks);
    }
}
