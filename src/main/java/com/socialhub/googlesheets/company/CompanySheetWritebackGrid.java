package com.socialhub.googlesheets.company;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Exact numeric sheetId grid targeting; only literal values in G/L/M. */
final class CompanySheetWritebackGrid {
    private CompanySheetWritebackGrid(){}
    enum TimeMode { LITERAL, COMPANY_FORMULA, UNSUPPORTED }
    record Grid(List<String> header,List<String> row,Set<Integer> formulas,TimeMode timeMode,boolean timeReady,boolean emptyTimeCell,CompanySheetColumnLayout layout){
        Grid(List<String> header,List<String> row,Set<Integer> formulas,TimeMode mode,boolean ready,boolean empty){
            this(header,row,formulas,mode,ready,empty,CompanySheetColumnLayout.legacy());
        }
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
    private static String headerTimeLabel(JsonNode cell,int time,int link){
        String display=cell.path("formattedValue").asText("");
        JsonNode effective=cell.path("effectiveValue");
        String actual=effective.path("stringValue").asText("");
        String formula=cell.path("userEnteredValue").path("formulaValue").asText("");
        String expected=companyFormulaLabel(formula,time,link);
        if(expected==null) return display;
        String expectedFormula=companyFormula(time,link).replace("Thời gian đăng",expected);
        if(!actual.isBlank()) return actual;
        // The circular formula may temporarily return an error or no cached value.
        // Its exact text proves the intended column label. Never accept a different
        // non-error label or numeric/bool result. Data-row M is validated separately.
        if(effective.has("numberValue") || effective.has("boolValue")) return "";
        if(display.isBlank() || effective.has("errorValue") || sameFormula(expectedFormula,display)
                || Set.of("#REF!","#ERROR!","#N/A","#VALUE!","#NUM!","#DIV/0!","#NAME?","#NULL!").contains(display))
            return expected;
        return display;
    }
    private static boolean sameFormula(String expected,String actual){
        return expected!=null && actual!=null && formulaKey(expected).equals(formulaKey(actual));
    }
    private static String companyFormula(int time,int link){
        String m=CompanySheetColumnLayout.letter(time),l=CompanySheetColumnLayout.letter(link);
        return COMPANY_FORMULA.replace("M:M","@TIME@").replace("L:L",l+":"+l).replace("@TIME@",m+":"+m);
    }
    // Allow the same exact formula with a recognized literal publish-time
    // label, not an arbitrary formula that happens to display that label.
    private static String companyFormulaLabel(String formula,int time,int link){
        if(formula==null) return null;
        int first=formula.indexOf('"'), end=first<0?-1:formula.indexOf('"',first+1);
        if(first<0||end<0) return null;
        String label=formula.substring(first+1,end);
        if(!Objects.equals(CompanySheetColumnLayout.role(label),12)) return null;
        return sameFormula(companyFormula(time,link).replace("Thời gian đăng",label),formula)?label:null;
    }
    private static List<String> physicalHeader(JsonNode cells){
        if(!cells.isArray()||cells.size()>CompanySheetColumnLayout.MAX_COLUMNS)
            throw new IllegalArgumentException("Unexpected header cells");
        List<String> header=new ArrayList<>();
        for(JsonNode cell:cells) header.add(cell.path("formattedValue").asText(""));
        int link=-1;
        for(int i=0;i<header.size();i++) if(Objects.equals(CompanySheetColumnLayout.role(header.get(i)),11)){
            if(link>=0) throw new IllegalArgumentException("Sai header cột L; cần Link bài viết (thiếu hoặc trùng)");
            link=i;
        }
        if(link>=0) for(int i=0;i<header.size();i++)
            if(i!=link) header.set(i,headerTimeLabel(cells.path(i),i,link));
        return List.copyOf(header);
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
                "startColumnIndex",0));
    }
    private static JsonNode exactSheet(JsonNode response,String spreadsheet,int gid){
        if(!spreadsheet.equals(response.path("spreadsheetId").asText()) || !response.path("sheets").isArray()
                || response.path("sheets").size()!=1) throw new IllegalArgumentException("Unexpected spreadsheet");
        JsonNode sheet=response.path("sheets").get(0);
        if(sheet.path("properties").path("sheetId").asInt(-1)!=gid) throw new IllegalArgumentException("Unexpected sheet");
        if(sheet.path("properties").path("gridProperties").path("columnCount").asInt(0)>CompanySheetColumnLayout.MAX_COLUMNS)
            throw new IllegalArgumentException("Company sheet exceeds 128 columns");
        return sheet;
    }
    static List<String> parseHeader(JsonNode response,String spreadsheet,int gid){
        JsonNode data=exactSheet(response,spreadsheet,gid).path("data");
        if(!data.isArray() || data.size()!=1) throw new IllegalArgumentException("Unexpected header grid");
        JsonNode grid=data.get(0);
        if(grid.path("startRow").asInt(0)!=0 || grid.path("startColumn").asInt(0)!=0 || grid.path("rowData").size()!=1)
            throw new IllegalArgumentException("Unexpected header grid");
        return physicalHeader(grid.path("rowData").get(0).path("values"));
    }
    static Map<String,Object> pageRequest(int gid,int start,int end){
        if(gid<0||start<2||end<start||end-start>=200) throw new IllegalArgumentException("Invalid page");
        return Map.of("includeGridData",true,"dataFilters",List.of(filter(gid,0),
                Map.of("gridRange",Map.of("sheetId",gid,"startRowIndex",start-1,"endRowIndex",end,"startColumnIndex",0))));
    }
    record Page(CompanySheetColumnLayout layout,List<List<String>> rows){}
    private static JsonNode block(JsonNode sheet,int start){
        JsonNode found=null;
        for(JsonNode grid:sheet.path("data")){
            if(grid.path("startColumn").asInt(0)!=0) throw new IllegalArgumentException("Unexpected grid");
            if(grid.path("startRow").asInt(0)==start){
                if(found!=null) throw new IllegalArgumentException("Duplicate grid");
                found=grid;
            }
        }
        if(found==null) throw new IllegalArgumentException("Missing grid");
        return found;
    }
    private static List<String> values(JsonNode row){
        JsonNode cells=row.path("values");
        if(cells.isMissingNode()) return List.of();
        if(!cells.isArray()||cells.size()>CompanySheetColumnLayout.MAX_COLUMNS) throw new IllegalArgumentException("Unexpected cells");
        List<String> out=new ArrayList<>();
        for(JsonNode cell:cells) out.add(cell.path("formattedValue").asText(""));
        return out;
    }
    static Page parsePage(JsonNode response,String spreadsheet,int gid,int start,int end){
        JsonNode sheet=exactSheet(response,spreadsheet,gid);
        if(sheet.path("data").size()!=2) throw new IllegalArgumentException("Unexpected page grids");
        JsonNode header=block(sheet,0).path("rowData");
        if(header.size()!=1) throw new IllegalArgumentException("Unexpected header");
        var layout=CompanySheetColumnLayout.resolve(physicalHeader(header.path(0).path("values")));
        JsonNode rows=block(sheet,start-1).path("rowData");
        if(rows.size()>end-start+1) throw new IllegalArgumentException("Unexpected page rows");
        List<List<String>> result=new ArrayList<>();
        for(JsonNode row:rows) result.add(layout.project(values(row)));
        return new Page(layout,List.copyOf(result));
    }
    static Grid parse(JsonNode response,String spreadsheet,int gid,int row){
        JsonNode sheet=exactSheet(response,spreadsheet,gid);
        if(sheet.path("data").size()!=2) throw new IllegalArgumentException("Unexpected grid count");
        JsonNode header=block(sheet,0).path("rowData"), data=block(sheet,row-1).path("rowData");
        if(header.size()!=1||data.size()>1) throw new IllegalArgumentException("Unexpected row");
        JsonNode h=header.path(0).path("values"), d=data.path(0).path("values");
        var rawHeader=physicalHeader(h);
        var layout=CompanySheetColumnLayout.resolve(rawHeader);
        var canonical=layout.project(values(data.path(0)));
        Set<Integer> formulas=new HashSet<>();
        for(int i=0;i<25;i++){
            int physical=layout.physical(i);
            if(physical<0) continue;
            if(d.path(physical).path("userEnteredValue").has("formulaValue")
                    ||h.path(physical).path("userEnteredValue").has("formulaValue")) formulas.add(i);
        }
        int t=layout.physical(12);
        JsonNode time=d.path(t);
        boolean override=time.path("userEnteredValue").size()>0;
        JsonNode effective=time.path("effectiveValue");
        boolean empty=!override&&effective.size()==0&&canonical.get(12).isEmpty();
        JsonNode number=effective.path("numberValue");
        boolean ready=number.isNumber()&&Double.isFinite(number.asDouble())&&number.asDouble()>0&&!canonical.get(12).isBlank();
        boolean invalid=effective.has("errorValue")||effective.has("boolValue")
                ||(effective.has("numberValue")&&!ready)||!effective.path("stringValue").asText("").isBlank()
                ||(!canonical.get(12).isBlank()&&!ready);
        JsonNode formula=h.path(t).path("userEnteredValue").path("formulaValue");
        TimeMode mode=formula.isMissingNode()?TimeMode.LITERAL:
                companyFormulaLabel(formula.asText(),t,layout.physical(11))!=null&&!override&&!invalid
                    ?TimeMode.COMPANY_FORMULA:TimeMode.UNSUPPORTED;
        return new Grid(CompanySheetRows.HEADER,canonical,Set.copyOf(formulas),mode,ready,empty,layout);
    }
    static Map<String,Object> writeRequest(int gid,int row,Map<String,String> cells,Set<Integer> formulas){
        return writeRequest(gid,row,cells,formulas,CompanySheetColumnLayout.legacy());
    }
    static Map<String,Object> writeRequest(int gid,int row,Map<String,String> cells,Set<Integer> formulas,CompanySheetColumnLayout layout){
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
                "start",Map.of("sheetId",gid,"rowIndex",row-1,"columnIndex",layout.physical(col)),
                "rows",List.of(Map.of("values",List.of(Map.of("userEnteredValue",Map.of("stringValue",entry.getValue()))))),
                "fields","userEnteredValue")));
        }
        return Map.of("requests",requests);
    }
}
