package com.socialhub.googlesheets.company;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Exact numeric sheetId grid targeting; only literal values in G/L/M. */
final class CompanySheetWritebackGrid {
    private CompanySheetWritebackGrid(){}
    record Grid(List<String> header,List<String> row,Set<Integer> formulas){}
    private static final Map<String,Integer> COLS=Map.of("G",6,"L",11,"M",12);

    static Map<String,Object> readRequest(int gid,int row){
        if(gid<0 || row<2 || row>10001) throw new IllegalArgumentException("Invalid grid");
        return Map.of("includeGridData",true,"dataFilters",List.of(filter(gid,0),filter(gid,row-1)));
    }
    private static Map<String,Object> filter(int gid,int offset){
        return Map.of("gridRange",Map.of("sheetId",gid,"startRowIndex",offset,"endRowIndex",offset+1,
                "startColumnIndex",0,"endColumnIndex",25));
    }
    static Grid parse(JsonNode response,String spreadsheet,int gid,int row){
        if(!spreadsheet.equals(response.path("spreadsheetId").asText()) || !response.path("sheets").isArray()
                || response.path("sheets").size()!=1) throw new IllegalArgumentException("Unexpected spreadsheet");
        JsonNode sheet=response.path("sheets").get(0);
        if(sheet.path("properties").path("sheetId").asInt(-1)!=gid) throw new IllegalArgumentException("Unexpected sheet");
        List<String> header=null,values=null;
        Set<Integer> formulas=new HashSet<>();
        for(JsonNode grid:sheet.path("data")){
            int start=grid.path("startRow").asInt(0);
            if(grid.path("startColumn").asInt(0)!=0 || grid.path("rowData").size()!=1)
                throw new IllegalArgumentException("Unexpected grid");
            JsonNode cells=grid.path("rowData").get(0).path("values");
            if(!cells.isArray() || cells.size()>25) throw new IllegalArgumentException("Unexpected cells");
            List<String> parsed=new ArrayList<>();
            for(int i=0;i<25;i++){
                JsonNode cell=cells.path(i);
                parsed.add(cell.path("formattedValue").asText(""));
                if(start==row-1 && cell.path("userEnteredValue").has("formulaValue")) formulas.add(i);
            }
            if(start==0 && header==null) header=List.copyOf(parsed);
            else if(start==row-1 && values==null) values=List.copyOf(parsed);
            else throw new IllegalArgumentException("Unexpected row");
        }
        if(header==null || values==null) throw new IllegalArgumentException("Missing grid");
        return new Grid(header,values,Set.copyOf(formulas));
    }
    static Map<String,Object> writeRequest(int gid,int row,Map<String,String> cells,Set<Integer> formulas){
        if(gid<0 || row<2 || row>10001 || cells.isEmpty() || cells.size()>3)
            throw new IllegalArgumentException("Invalid update");
        List<Map<String,Object>> requests=new ArrayList<>();
        for(var entry:cells.entrySet()){
            String key=entry.getKey();
            if(key==null||key.isEmpty()) throw new IllegalArgumentException("Unsafe key");
            Integer col=COLS.get(key.substring(0,1));
            if(col==null || !key.equals(key.substring(0,1)+row) || formulas.contains(col)
                    || entry.getValue()==null || entry.getValue().isBlank())
                throw new IllegalArgumentException("Unsafe update");
            requests.add(Map.of("updateCells",Map.of(
                "start",Map.of("sheetId",gid,"rowIndex",row-1,"columnIndex",col),
                "rows",List.of(Map.of("values",List.of(Map.of("userEnteredValue",Map.of("stringValue",entry.getValue()))))),
                "fields","userEnteredValue")));
        }
        return Map.of("requests",requests);
    }
}
