package com.socialhub.media.drive;
import java.util.*;
/** Only registered Company Threads may opt into the ordered mixed media layouts. */
public final class DriveThreadsImportRules {
    private DriveThreadsImportRules(){}
    public record Asset(String sourceUrl,String publicUrl,String type,String mappingKey,int sourceOrdinal){}
    /** The original pair is VIDEO, IMAGE. The new explicit Sheet layout is 2–10 IMAGEs, then VIDEO.
     * Do not reorder at import or publish: the approved fingerprint and media snapshot bind that order. */
    public static boolean isCompanyMixedOrder(List<String> types) {
        if (types.equals(List.of("VIDEO","IMAGE"))) return true;
        if (types.size()<3 || types.size()>11 || !"VIDEO".equals(types.getLast())) return false;
        return types.subList(0,types.size()-1).stream().allMatch("IMAGE"::equals);
    }
    public static List<Asset> validate(List<Asset> items,String explicitType){
        return validate(items,explicitType,false);
    }
    public static List<Asset> validate(List<Asset> items,String explicitType,boolean companyThreads){
        String type=Objects.toString(explicitType,"").strip().toUpperCase(Locale.ROOT);
        if(items.isEmpty()||items.size()>20)throw new IllegalArgumentException("Threads requires 1 to 20 media for mapped rows");
        long videos=items.stream().filter(a->"VIDEO".equals(a.type())).count();
        if (type.equals("MIXED_CAROUSEL")) {
            if(!companyThreads || !isCompanyMixedOrder(items.stream().map(Asset::type).toList()))
                throw new IllegalArgumentException("Company mixed carousel requires the legacy video/image pair or 2-10 images followed by one video");
            Set<String> sources=new HashSet<>();
            for(int i=0;i<items.size();i++){
                var a=items.get(i);
                if(a.sourceOrdinal()!=i+1 || a.sourceUrl()==null || a.sourceUrl().isBlank()
                        || a.publicUrl()==null || a.publicUrl().isBlank() || !sources.add(a.sourceUrl()))
                    throw new IllegalArgumentException("Invalid mixed carousel source mapping or order");
            }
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
