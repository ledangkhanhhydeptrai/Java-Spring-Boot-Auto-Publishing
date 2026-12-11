package com.socialhub.threads;
import com.fasterxml.jackson.databind.ObjectMapper;
/** Local JSON contract checks, no credentials or provider calls. */
public final class CompanyThreadsQuotaSmoke {
    public static void main(String[] args) throws Exception {
        var mapper=new ObjectMapper();
        String[] yes={"{\"data\":[{\"quota_usage\":0,\"config\":{\"quota_total\":1,\"quota_duration\":86400}}]}",
            "{\"data\":[{\"quota_usage\":249,\"config\":{\"quota_total\":250,\"quota_duration\":86400}}]}"};
        String[] no={"{}","{\"data\":[]}","{\"data\":[{}]}","{\"data\":[{\"quota_usage\":250,\"config\":{\"quota_total\":250,\"quota_duration\":86400}}]}",
            "{\"data\":[{\"quota_usage\":251,\"config\":{\"quota_total\":250,\"quota_duration\":86400}}]}",
            "{\"data\":[{\"quota_usage\":-1,\"config\":{\"quota_total\":250,\"quota_duration\":86400}}]}",
            "{\"data\":[{\"quota_usage\":\"0\",\"config\":{\"quota_total\":250,\"quota_duration\":86400}}]}",
            "{\"data\":[{\"quota_usage\":0,\"config\":{\"quota_total\":0,\"quota_duration\":86400}}]}",
            "{\"data\":[{\"quota_usage\":0,\"config\":{\"quota_total\":250}}]}",
            "{\"data\":[{\"quota_usage\":0,\"config\":{\"quota_total\":250,\"quota_duration\":0}}]}",
            "{\"data\":[{},{}]}","{\"error\":{\"code\":190}}"};
        int count=0;
        for(String s:yes){if(!ThreadsPublishingService.companyQuotaHasRoom(mapper.readTree(s)))throw new AssertionError(s);count++;}
        for(String s:no){if(ThreadsPublishingService.companyQuotaHasRoom(mapper.readTree(s)))throw new AssertionError(s);count++;}
        if(ThreadsPublishingService.companyQuotaHasRoom(null))throw new AssertionError("null");count++;
        System.out.println("COMPANY THREADS QUOTA PASS: "+count);
    }
}
