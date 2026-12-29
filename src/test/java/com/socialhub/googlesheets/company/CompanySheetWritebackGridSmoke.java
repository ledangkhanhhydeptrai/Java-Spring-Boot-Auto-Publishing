package com.socialhub.googlesheets.company;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;

public class CompanySheetWritebackGridSmoke {
    private static int count;
    private static void check(boolean b){if(!b)throw new AssertionError("Check "+(count+1));count++;}
    private static void reject(Runnable r){try{r.run();}catch(IllegalArgumentException e){count++;return;}throw new AssertionError("Expected rejection");}
    public static void main(String[] args)throws Exception{
        count=0;
        var mapper=new ObjectMapper();
        String id="12345678901234567890";
        int gid=42,row=7;
        var read=mapper.valueToTree(CompanySheetWritebackGrid.readRequest(gid,row));
        check(read.path("dataFilters").size()==2);
        check(read.at("/dataFilters/0/gridRange/sheetId").asInt()==42);
        check(read.at("/dataFilters/1/gridRange/startRowIndex").asInt()==6);
        check(read.at("/dataFilters/1/gridRange/endColumnIndex").isMissingNode());
        var header=mapper.createArrayNode();
        CompanySheetRows.HEADER.forEach(h->header.addObject().put("formattedValue",h));
        var data=mapper.createArrayNode();
        data.addObject().putArray("rowData").addObject().set("values",header);
        var v=mapper.createArrayNode();
        for(int i=0;i<25;i++)v.addObject();
        ((com.fasterxml.jackson.databind.node.ObjectNode)v.get(2)).putObject("userEnteredValue").put("stringValue","Test");
        ((com.fasterxml.jackson.databind.node.ObjectNode)v.get(6)).put("formattedValue","Đăng");
        ((com.fasterxml.jackson.databind.node.ObjectNode)v.get(11)).putObject("userEnteredValue").put("formulaValue","=IF(TRUE,\"\",\"\")");
        data.addObject().put("startRow",6).putArray("rowData").addObject().set("values",v);
        var response=mapper.createObjectNode().put("spreadsheetId",id);
        var sheet=response.putArray("sheets").addObject();
        sheet.putObject("properties").put("sheetId",gid);
        sheet.set("data",data);
        var grid=CompanySheetWritebackGrid.parse(response,id,gid,row);
        check(grid.header().equals(CompanySheetRows.HEADER));
        check(grid.row().size()==25);
        check(grid.row().get(6).equals("Đăng"));
        check(grid.formulas().equals(Set.of(11)));
        reject(()->CompanySheetWritebackGrid.parse(response,id,43,row));
        reject(()->CompanySheetWritebackGrid.parse(response,id,gid,8));
        reject(()->CompanySheetWritebackGrid.parse(response,"another",gid,row));
        reject(()->CompanySheetWritebackGrid.writeRequest(gid,row,Map.of("L7","link"),grid.formulas()));
        reject(()->CompanySheetWritebackGrid.writeRequest(gid,row,Map.of("N7","bad"),Set.of()));
        reject(()->CompanySheetWritebackGrid.writeRequest(gid,row,Map.of("G8","bad"),Set.of()));
        reject(()->CompanySheetWritebackGrid.writeRequest(gid,row,Map.of("G7",""),Set.of()));
        reject(()->CompanySheetWritebackGrid.readRequest(gid,1));
        var write=mapper.valueToTree(CompanySheetWritebackGrid.writeRequest(gid,row,Map.of("G7","Hoàn thành","L7","https://www.threads.com/@test/post/123","M7","10/12/2026 15:00:00"),Set.of()));
        check(write.path("requests").size()==3);
        Set<Integer> cols=new HashSet<>();
        for(var req:write.path("requests")){
            check(req.at("/updateCells/start/sheetId").asInt()==gid);
            check(req.at("/updateCells/start/rowIndex").asInt()==row-1);
            check(req.at("/updateCells/fields").asText().equals("userEnteredValue"));
            cols.add(req.at("/updateCells/start/columnIndex").asInt());
            check(req.at("/updateCells/rows/0/values/0/userEnteredValue/stringValue").isTextual());
        }
        check(cols.equals(Set.of(6,11,12)));
        var highRead=mapper.valueToTree(CompanySheetWritebackGrid.readRequest(gid,25002));
        check(highRead.at("/dataFilters/1/gridRange/startRowIndex").asInt()==25001);
        check(highRead.at("/dataFilters/1/gridRange/endRowIndex").asInt()==25002);
        var highWrite=mapper.valueToTree(CompanySheetWritebackGrid.writeRequest(gid,25002,Map.of("G25002","Hoàn thành"),Set.of()));
        check(highWrite.at("/requests/0/updateCells/start/rowIndex").asInt()==25001);
        reject(()->CompanySheetWritebackGrid.writeRequest(gid,25002,Map.of("G25001","bad"),Set.of()));
        System.out.println("CompanySheetWritebackGrid "+count+" checks PASS");
    }
}
