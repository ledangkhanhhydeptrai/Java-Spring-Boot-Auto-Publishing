package com.socialhub.googlesheets.company;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Exact numeric sheetId grid targeting; only literal values in G/L/M. */
final class CompanySheetWritebackGrid {
    private CompanySheetWritebackGrid(){}
    enum TimeMode { LITERAL, COMPANY_FORMULA, UNSUPPORTED }
    record Grid(List<String> header,List<String> row,Set<Integer> formulas,TimeMode timeMode,boolean timeReady,boolean emptyTimeCell){
        Grid(List<String> header,List<String> row,Set<Integer> formulas,TimeMode mode,boolean ready){
            this(header,row,formulas,mode,ready,false);
        }
        Grid(List<String> header,List<String> row,Set<Integer> formulas){
            this(header,row,formulas,TimeMode.LITERAL,false);
        }
        boolean unsafePublishResultFormula(){
            return timeMode==TimeMode.UNSUPPORTED || formulas.contains(6) || formulas.contains(11)
                    || (formulas.contains(12) && timeMode!=TimeMode.COMPANY_FORMULA);
        }
    }
    private static final String COMPANY_FORMULA =
            "=ARRAYFORMULA(IF(ROW(M:M)=1,\"Thời gian đăng\",IFS(L:L=\"\",\"\",M:M<>\"\",M:M,1*1,NOW())))";
    // Strip whitespace and fold case only outside quoted strings.
    private static String formulaKey(String formula) {
        StringBuilder out=new StringBuilder();
        boolean quoted=false;
        for (int i=0;i<formula.length();i++){
            char ch=formula.charAt(i);
            if(ch=='"'){quoted=!quoted;out.append(ch);}
            else if(quoted)out.append(ch);
            else if(!Character.isWhitespace(ch))out.append(Character.toUpperCase(ch));
        }
        return out.toString();
    }
    static boolean isCompanyFormula(String formula){
        return formula!=null && formulaKey(COMPANY_FORMULA).equals(formulaKey(formula));
    }
    // M1 is a formula-owned header. Trust only the exact company formula's literal
    // label, not an arbitrary error or a different formula. Other headers are unchanged.
    private static String headerTimeLabel(JsonNode cell){
        String display=cell.path("formattedValue").asText("");
        JsonNode effective=cell.path("effectiveValue");
        String actual=effective.path("stringValue").asText("");
        String formula=cell.path("userEnteredValue").path("formulaValue").asText("");
        if(!isCompanyFormula(formula)) return display;
        String expected=CompanySheetRows.HEADER.get(12);
        if(!actual.isBlank()) return actual;
        // The circular formula may temporarily return an error or no cached value.
        // Its exact text proves the intended column label. Never accept a different
        // non-error label or numeric/bool result. Data-row M is validated separately.
        if(effective.has("numberValue") || effective.has("boolValue")) return "";
        if(display.isBlank() || effective.has("errorValue") || isCompanyFormula(display)
                || Set.of("#REF!","#ERROR!","#N/A","#VALUE!","#NUM!","#DIV/0!","#NAME?","#NULL!").contains(display))
            return expected;
        return display;
    }
    static Map<String,Object> headerRequest(int gid){
        if(gid<0) throw new IllegalArgumentException("Invalid grid");
        return Map.of("includeGridData",true,"dataFilters",List.of(filter(gid,0)));
    }
    private static final Map<String,Integer> COLS=Map.of("G",6,"L",11,"M",12);

    static Map<String,Object> readRequest(int gid,int row){
        if(gid<0 || row<2) throw new IllegalArgumentException("Invalid grid");
        return Map.of("includeGridData",true,"dataFilters",List.of(filter(gid,0),filter(gid,row-1)));
    }
    private static Map<String,Object> filter(int gid,int offset){
        return Map.of("gridRange",Map.of("sheetId",gid,"startRowIndex",offset,"endRowIndex",offset+1,
                "startColumnIndex",0,"endColumnIndex",25));
    }
    private static JsonNode exactSheet(JsonNode response,String spreadsheet,int gid){
        if(!spreadsheet.equals(response.path("spreadsheetId").asText()) || !response.path("sheets").isArray()
                || response.path("sheets").size()!=1) throw new IllegalArgumentException("Unexpected spreadsheet");
        JsonNode sheet=response.path("sheets").get(0);
        if(sheet.path("properties").path("sheetId").asInt(-1)!=gid) throw new IllegalArgumentException("Unexpected sheet");
        return sheet;
    }
    static List<String> parseHeader(JsonNode response,String spreadsheet,int gid){
        JsonNode data=exactSheet(response,spreadsheet,gid).path("data");
        if(!data.isArray() || data.size()!=1) throw new IllegalArgumentException("Unexpected header grid");
        JsonNode grid=data.get(0);
        if(grid.path("startRow").asInt(0)!=0 || grid.path("startColumn").asInt(0)!=0 || grid.path("rowData").size()!=1)
            throw new IllegalArgumentException("Unexpected header grid");
        JsonNode cells=grid.path("rowData").get(0).path("values");
        if(!cells.isArray() || cells.size()>25) throw new IllegalArgumentException("Unexpected header cells");
        List<String> header=new ArrayList<>();
        for(int i=0;i<25;i++) header.add(i==12?headerTimeLabel(cells.path(i)):cells.path(i).path("formattedValue").asText(""));
        return List.copyOf(header);
    }
    static Grid parse(JsonNode response,String spreadsheet,int gid,int row){
        JsonNode sheet=exactSheet(response,spreadsheet,gid);
        List<String> header=null,values=null;
        Set<Integer> formulas=new HashSet<>();
        String headerFormula=null;
        boolean emptyTimeCell=false, rowTimeOverride=false, timeReady=false, timeInvalid=false;
        for(JsonNode grid:sheet.path("data")){
            int start=grid.path("startRow").asInt(0);
            if(grid.path("startColumn").asInt(0)!=0 || grid.path("rowData").size()!=1)
                throw new IllegalArgumentException("Unexpected grid");
            JsonNode cells=grid.path("rowData").get(0).path("values");
            if(!cells.isArray() || cells.size()>25) throw new IllegalArgumentException("Unexpected cells");
            List<String> parsed=new ArrayList<>();
            for(int i=0;i<25;i++){
                JsonNode cell=cells.path(i);
                parsed.add(i==12 && start==0 ? headerTimeLabel(cell):cell.path("formattedValue").asText(""));
                if(i==12 && start==0 && cell.path("userEnteredValue").has("formulaValue"))
                    headerFormula=cell.path("userEnteredValue").path("formulaValue").asText();
                if(i==12 && start==row-1){
                    rowTimeOverride=cell.path("userEnteredValue").size()>0;
                    JsonNode effective=cell.path("effectiveValue");
                    emptyTimeCell=!rowTimeOverride && effective.size()==0 && parsed.get(i).isEmpty();
                    JsonNode number=effective.path("numberValue");
                    timeReady=number.isNumber() && Double.isFinite(number.asDouble()) &&
                            number.asDouble()>0 && !parsed.get(i).isBlank();
                    timeInvalid=effective.has("errorValue") || effective.has("boolValue") ||
                            (effective.has("numberValue") && !timeReady) ||
                            !effective.path("stringValue").asText("").isBlank() ||
                            (!parsed.get(i).isBlank() && !timeReady);
                }
                if(start==row-1 && cell.path("userEnteredValue").has("formulaValue")) formulas.add(i);
            }
            if(start==0 && header==null) header=List.copyOf(parsed);
            else if(start==row-1 && values==null) values=List.copyOf(parsed);
            else throw new IllegalArgumentException("Unexpected row");
        }
        if(header==null || values==null) throw new IllegalArgumentException("Missing grid");
        TimeMode mode=headerFormula==null ? TimeMode.LITERAL :
                isCompanyFormula(headerFormula) && !rowTimeOverride && !timeInvalid
                        ? TimeMode.COMPANY_FORMULA : TimeMode.UNSUPPORTED;
        if(headerFormula!=null) formulas.add(12);
        return new Grid(header,values,Set.copyOf(formulas),mode,timeReady,emptyTimeCell);
    }
    static Map<String,Object> writeRequest(int gid,int row,Map<String,String> cells,Set<Integer> formulas){
        if(gid<0 || row<2 || cells.isEmpty() || cells.size()>3)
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
