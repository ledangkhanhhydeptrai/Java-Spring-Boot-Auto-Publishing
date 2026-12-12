package com.socialhub.googlesheets.company;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CompanySheetFormulaTest {
    private static final String FORMULA="=ARRAYFORMULA(if(row(M:M)=1,\"Thời gian đăng\",IFS(L:L=\"\",\"\",M:M<>\"\",M:M,1*1,Now())))";
    private static final String ID="testSpreadsheet1234567890";
    private static final ObjectMapper MAPPER=new ObjectMapper();
    @Test void receiptRules(){CompanySheetFormulaSmoke.main(new String[0]);}
    @Test void formulaMatching(){
        assertTrue(CompanySheetWritebackGrid.isCompanyFormula(FORMULA));
        assertTrue(CompanySheetWritebackGrid.isCompanyFormula(FORMULA.replace("IFS(","IFS( ")));
        assertFalse(CompanySheetWritebackGrid.isCompanyFormula(FORMULA.replace("NOW","TODAY").replace("Now","Today")));
        assertFalse(CompanySheetWritebackGrid.isCompanyFormula(FORMULA.replace("L:L","K:K")));
    }
    private static CompanySheetWritebackGrid.Grid grid(String formula,String time,boolean override,boolean error){
        var result=MAPPER.createObjectNode();
        result.put("spreadsheetId",ID);
        var sheet=result.putArray("sheets").addObject();
        sheet.putObject("properties").put("sheetId",123);
        var data=sheet.putArray("data");
        var h=data.addObject().put("startRow",0).putArray("rowData").addObject().putArray("values");
        for(int i=0;i<25;i++){
            ObjectNode cell=h.addObject();
            cell.put("formattedValue",CompanySheetRows.HEADER.get(i));
            if(i==12 && formula!=null) cell.putObject("userEnteredValue").put("formulaValue",formula);
        }
        var values=data.addObject().put("startRow",5).putArray("rowData").addObject().putArray("values");
        for(int i=0;i<25;i++){
            ObjectNode cell=values.addObject();
            if(i!=12)continue;
            cell.put("formattedValue",time);
            if(override)cell.putObject("userEnteredValue").put("stringValue",time);
            if(error)cell.putObject("effectiveValue").putObject("errorValue").put("type","REF");
            else if(!time.isBlank())cell.putObject("effectiveValue").put("numberValue",46367.3426157);
        }
        return CompanySheetWritebackGrid.parse(result,ID,123,6);
    }
    @Test void protectsFormulaColumn(){
        var grid=grid(FORMULA,"11/12/2026 8:13:22",false,false);
        assertEquals(CompanySheetWritebackGrid.TimeMode.COMPANY_FORMULA,grid.timeMode());
        assertTrue(grid.timeReady());
        assertTrue(grid.formulas().contains(12));
        assertThrows(IllegalArgumentException.class,()->CompanySheetWritebackGrid.writeRequest(123,6,Map.of("M6","bad"),grid.formulas()));
        assertDoesNotThrow(()->CompanySheetWritebackGrid.writeRequest(123,6,Map.of("G6","Hoàn thành","L6","https://www.threads.com/@a/post/b"),grid.formulas()));
    }
    @Test void failsClosedOnUnknownFormulaOrOverride(){
        assertEquals(CompanySheetWritebackGrid.TimeMode.UNSUPPORTED,grid("=NOW()","11/12/2026 8:13:22",false,false).timeMode());
        assertEquals(CompanySheetWritebackGrid.TimeMode.UNSUPPORTED,grid(FORMULA,"11/12/2026 8:13:22",true,false).timeMode());
        assertEquals(CompanySheetWritebackGrid.TimeMode.UNSUPPORTED,grid(FORMULA,"#REF!",false,true).timeMode());
        var pending=grid(FORMULA,"",false,false);
        assertEquals(CompanySheetWritebackGrid.TimeMode.COMPANY_FORMULA,pending.timeMode());
        assertFalse(pending.timeReady());
        assertEquals(CompanySheetWritebackGrid.TimeMode.LITERAL,grid(null,"",false,false).timeMode());
    }
}
