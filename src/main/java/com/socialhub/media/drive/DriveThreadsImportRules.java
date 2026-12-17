package com.socialhub.media.drive;
import java.util.*;
/** Only registered Company Threads may opt into an exact video + image pair. */
public final class DriveThreadsImportRules {
    private DriveThreadsImportRules(){}
    public record Asset(String sourceUrl,String publicUrl,String type,String mappingKey,int sourceOrdinal){}
    public static List<Asset> validate(List<Asset> items,String explicitType){
        return validate(items,explicitType,false);
    }
    public static List<Asset> validate(List<Asset> items,String explicitType,boolean companyThreads){
        String type=Objects.toString(explicitType,"").strip().toUpperCase(Locale.ROOT);
        if(items.isEmpty()||items.size()>20)throw new IllegalArgumentException("Threads requires 1 to 20 media for mapped rows");
        long videos=items.stream().filter(a->"VIDEO".equals(a.type())).count();
        if (type.equals("MIXED_CAROUSEL")) {
            if(!companyThreads || items.size()!=2 || videos!=1
                    || !"VIDEO".equals(items.get(0).type()) || !"IMAGE".equals(items.get(1).type())
                    || items.get(0).sourceOrdinal()!=1 || items.get(1).sourceOrdinal()!=2)
                throw new IllegalArgumentException("Company mixed carousel requires one video then one image");
            return List.copyOf(items);
        }
        if(items.stream().anyMatch(a->!Set.of("IMAGE","VIDEO").contains(a.type()))||videos>0&&items.size()!=1)
            throw new IllegalArgumentException("Threads allows one video or up to 20 images, not mixed media");
        if(!type.isEmpty()&&!Set.of("IMAGE","VIDEO","REEL").contains(type))throw new IllegalArgumentException("Invalid explicit Threads media type");
        if(type.equals("IMAGE")&&videos!=0||Set.of("VIDEO","REEL").contains(type)&&videos!=1)throw new IllegalArgumentException("Media type differs from Drive file");
        if(type.equals("REEL")){
            var a=items.getFirst();return List.of(new Asset(a.sourceUrl(),a.publicUrl(),"REEL",a.mappingKey(),a.sourceOrdinal()));
        }
        return List.copyOf(items);
    }
}
