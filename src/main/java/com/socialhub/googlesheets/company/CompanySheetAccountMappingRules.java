package com.socialhub.googlesheets.company;

import java.util.*;

/** Exact Account_key mapping within the source spreadsheet. No tokens or provider calls. */
final class CompanySheetAccountMappingRules {
    private CompanySheetAccountMappingRules() {}
    record Target(String username,String externalId) {}
    record Lookup(Map<String,Target> targets,Set<String> invalid) {}
    record Result(String state,Target target) {}
    static Lookup parse(List<List<String>> rows) {
        if(rows.isEmpty() || !cell(rows.getFirst(),0).equalsIgnoreCase("Account_key")
                || !cell(rows.getFirst(),1).equalsIgnoreCase("Threads_username")
                || !cell(rows.getFirst(),2).equalsIgnoreCase("Threads_User_Id"))
            throw new IllegalArgumentException("ACCOUNT_SETTINGS_HEADER");
        Map<String,Target> targets=new HashMap<>();
        Set<String> invalid=new HashSet<>();
        for(int i=1;i<rows.size();i++) {
            var row=rows.get(i);
            String key=cell(row,0),name=cell(row,1),id=cell(row,2);
            if(key.isBlank()) continue;
            if(key.length()>120 || !name.matches("@?[A-Za-z0-9._]{1,30}") || !id.matches("[0-9]{1,40}")) {
                invalid.add(key);continue;
            }
            var target=new Target(name,id);
            var previous=targets.putIfAbsent(key,target);
            if(previous!=null && !previous.equals(target)) invalid.add(key);
        }
        return new Lookup(Map.copyOf(targets),Set.copyOf(invalid));
    }
    static Result resolve(Lookup lookup,String page,String key) {
        page=page.strip();key=key.strip();
        if(key.isBlank()) return new Result("ACCOUNT_KEY_MISSING",null);
        if(lookup.invalid().contains(key)) return new Result("ACCOUNT_KEY_INVALID_OR_CONFLICT",null);
        Target target=lookup.targets().get(key);
        if(target==null) return new Result("ACCOUNT_KEY_NOT_FOUND",null);
        if(!page.isBlank() && !page.equals(target.externalId())) return new Result("PAGE_ID_MISMATCH",null);
        return new Result("MAPPED",target);
    }
    static String cell(List<String> cells,int index) {
        return index<cells.size()?Objects.toString(cells.get(index),"").strip():"";
    }
}
