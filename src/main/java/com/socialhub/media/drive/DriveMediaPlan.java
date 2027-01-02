package com.socialhub.media.drive;

import com.socialhub.media.service.implement.CloudinaryImageUrl;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

/** Pure planning layer: no HTTP, database or publishing side effects. */
public final class DriveMediaPlan {
    private DriveMediaPlan() {}
    /** A definite media-format rejection, distinct from permission, transport and budget failures. */
    static final class UnsupportedMimeException extends IllegalArgumentException {
        UnsupportedMimeException() { super("Unsupported or unknown Drive media MIME"); }
    }
    /** Authorized file lacks the metadata needed for verified media transfer. */
    static final class MissingRevisionMetadata extends IllegalArgumentException {
        MissingRevisionMetadata() { super("Drive file lacks size or revision checksum"); }
    }
    /** Definite mismatch of declared MIME and validated bytes. */
    static final class MediaSignatureException extends IllegalStateException {
        MediaSignatureException(){super("Drive bytes do not match supported media format");}
    }
    /** A verified file changed or its byte stream could not be completed. Not an authorization error. */
    static final class AssetRetryException extends IllegalStateException {
        final DriveMediaRetryReason reason;
        AssetRetryException(DriveMediaRetryReason reason) { super(reason.name()); this.reason=reason; }
    }
    /** Only an otherwise verified file exceeding the selected byte ceiling. */
    static final class MediaSizeException extends IllegalArgumentException {
        final String type;
        final long bytes, limit;
        MediaSizeException(String type,long bytes,long limit) {
            super("Drive file exceeds configured "+type+" size limit");
            this.type=type; this.bytes=bytes; this.limit=limit;
        }
    }
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{10,200}");
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{1,200}");
    public static final String FOLDER = "application/vnd.google-apps.folder";
    public record Source(String id, String key, String url, String type) {}
    public record FileInfo(String id, String key, String name, String mime, long size,
                           String version, String md5, boolean downloadable, boolean trashed, String driveId) {}
    public record Asset(String sourceUrl, String driveId, String resourceKey, String name, String mime,
                        long size, String version, String md5, String type, String publicUrl) {}
    public record Plan(List<Asset> assets, List<String> ignored, long bytes, String fingerprint) {}
    public interface Drive {
        FileInfo get(String id, String key);
        List<FileInfo> children(FileInfo folder);
    }
    public record Limits(int maxFiles, int maxEntries, int maxDepth, long maxImage, long maxVideo, long maxTotal) {
        public Limits {
            if (maxFiles<1 || maxFiles>5000 || maxEntries<maxFiles || maxEntries>5000 || maxDepth<0 || maxDepth>20
                || maxImage<1 || maxImage>CompanyMediaSizePolicy.THREADS_IMAGE_INPUT_MAX || maxVideo<1 || maxVideo>CompanyMediaSizePolicy.THREADS_LOCAL_INPUT_MAX
                || maxTotal<1 || maxTotal>CompanyMediaSizePolicy.MAX_PLAN_BYTES) throw new IllegalArgumentException("Invalid Drive media limits");
        }
    }
    public static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception ex) { throw new IllegalStateException("SHA-256 unavailable",ex); }
    }
    public static boolean validId(String id) { return id!=null && ID.matcher(id).matches(); }
    public static boolean validKey(String key) { return key!=null && KEY.matcher(key).matches(); }
    public static boolean videoUrl(String url) {
        try {
            URI u=URI.create(url); String p=u.getRawPath();
            return "https".equalsIgnoreCase(u.getScheme()) && "res.cloudinary.com".equalsIgnoreCase(u.getHost())
                && u.getUserInfo()==null && u.getPort()==-1 && u.getRawQuery()==null && u.getRawFragment()==null
                && p!=null && !p.contains("%") && !p.contains("\\") && !p.endsWith("/") && p.matches("/[^/]+/video/upload/.+")
                && Arrays.stream(p.split("/",-1)).noneMatch(s->s.equals(".")||s.equals(".."));
        } catch (RuntimeException e) { return false; }
    }
    public static Source parse(String url) {
        if (url==null || url.length()>2048) throw new IllegalArgumentException("Invalid media URL length");
        if (CloudinaryImageUrl.isDirectImageUrl(url)) return new Source(null,null,url,"IMAGE");
        if (videoUrl(url)) return new Source(null,null,url,"VIDEO");
        URI u=URI.create(url);
        if (!"https".equalsIgnoreCase(u.getScheme()) || u.getUserInfo()!=null || u.getPort()!=-1 || u.getRawFragment()!=null
                || !("drive.google.com".equalsIgnoreCase(u.getHost()) || "www.drive.google.com".equalsIgnoreCase(u.getHost())))
            throw new IllegalArgumentException("Use HTTPS Google Drive or direct Cloudinary media URLs");
        Map<String,String> query=new HashMap<>();
        if(u.getRawQuery()!=null) for(String item:u.getRawQuery().split("&")) {
            String[] pair=item.split("=",2); if(pair.length!=2) continue;
            String k=URLDecoder.decode(pair[0],StandardCharsets.UTF_8), v=URLDecoder.decode(pair[1],StandardCharsets.UTF_8);
            if(query.putIfAbsent(k,v)!=null) throw new IllegalArgumentException("Duplicate Drive URL parameter");
        }
        String path=u.getPath(), id=null;
        if(path!=null) {
            var m=Pattern.compile("^/(?:file/d/|(?:drive/(?:u/[0-9]+/)?)?folders/)([A-Za-z0-9_-]{10,200})(?:/.*)?$").matcher(path);
            if(m.matches()) id=m.group(1);
            else if(path.equals("/open")||path.equals("/uc")) id=query.get("id");
        }
        String key=query.get("resourcekey");
        if(!validId(id)|| (key!=null&&!validKey(key))) throw new IllegalArgumentException("Invalid Drive file/folder ID or resource key");
        return new Source(id,key,url,null);
    }
    public static Plan plan(String first, String second, Set<String> roots, Drive drive, Limits limits) {
        State s=new State(drive,limits);
        int sources=0;
        for(String cell:new String[]{first,second}) {
            if(cell==null) continue;
            if(cell.length()>65536) throw new IllegalArgumentException("Media cell too large");
            for(String raw:cell.split("\\R")) {
                if(raw.isBlank()) continue;
                if(++sources>limits.maxFiles()) throw new IllegalArgumentException("Too many source URLs");
                Source src=parse(raw.strip());
                if(src.id()==null) {
                    if(s.seenAssets.add("url:"+src.url())) s.add(new Asset(src.url(),null,null,"Cloudinary",null,0,null,null,src.type(),src.url()));
                } else {
                    if(!roots.contains(src.id())) throw new IllegalArgumentException("Drive source root is not authorized for this workspace");
                    FileInfo f=drive.get(src.id(),src.key());
                    if(!src.id().equals(f.id())) throw new IllegalStateException("Drive returned a different root ID");
                    s.walk(f,src.url(),src.key(),0,true);
                }
            }
        }
        if(s.assets.isEmpty()) throw new IllegalArgumentException("No supported media found in D/E");
        // Include all discovered assets and ignored entries; changed folder membership or file revision invalidates preview.
        StringBuilder signature=new StringBuilder();
        for(Asset a:s.assets) append(signature,a.sourceUrl(),a.driveId(),a.name(),a.mime(),a.size(),a.version(),a.md5(),a.type(),a.publicUrl());
        for(String x:s.ignored) append(signature,x);
        return new Plan(List.copyOf(s.assets),List.copyOf(s.ignored),s.bytes,sha256(signature.toString()));
    }
    public static int batchEnd(Plan plan,int cursor,int maxCount,long byteBudget) {
        if(cursor<0 || cursor>=plan.assets().size() || maxCount<1 || maxCount>10 || byteBudget<1)
            throw new IllegalArgumentException("Invalid batch range");
        int end=cursor; long bytes=0;
        while(end<plan.assets().size() && end-cursor<maxCount) {
            Asset a=plan.assets().get(end);
            // A video gets its own request; one eligible file can exceed the soft batch budget.
            if(end>cursor && ("VIDEO".equals(a.type()) || bytes+a.size()>byteBudget)) break;
            bytes+=a.size(); end++;
            if("VIDEO".equals(a.type())) break;
        }
        return end;
    }
    private static void append(StringBuilder b,Object... values) {
        for(Object v:values) {String x=Objects.toString(v,""); b.append(x.length()).append(':').append(x).append(';');}
    }
    public static String assetKey(UUID workspace,Asset asset) {
        if(asset.driveId()==null || asset.version()==null) throw new IllegalArgumentException("Drive revision is required");
        return "drive_v2_"+sha256(workspace+"|"+asset.driveId()+"|"+asset.version()+"|"+asset.md5()+"|"+asset.type()+(DriveImageFormats.normalize(asset.mime())?"|jpg-v1":""));
    }
    private static final class State {
        final Drive drive; final Limits limits; final List<Asset> assets=new ArrayList<>(); final List<String> ignored=new ArrayList<>();
        final Set<String> seenAssets=new HashSet<>(), seenFolders=new HashSet<>(); int entries; long bytes;
        State(Drive d,Limits l){drive=d;limits=l;}
        void add(Asset a) {
            if(assets.size()>=limits.maxFiles()) throw new IllegalArgumentException("Media file count exceeds configured limit");
            bytes=Math.addExact(bytes,a.size()); if(bytes>limits.maxTotal()) throw new IllegalArgumentException("Total Drive bytes exceed configured limit");
            assets.add(a);
        }
        void walk(FileInfo f,String source,String inheritedKey,int depth,boolean root) {
            if(++entries>limits.maxEntries()) throw new IllegalArgumentException("Drive scan exceeds configured entry limit");
            if(depth>limits.maxDepth()) throw new IllegalArgumentException("Drive folder depth exceeds configured limit");
            if(!validId(f.id()) || f.trashed()) throw new IllegalArgumentException("Invalid or trashed Drive entry");
            String key=f.key()!=null&&!f.key().isBlank()?f.key():inheritedKey;
            if(key!=null&&!validKey(key)) throw new IllegalArgumentException("Invalid Drive resource key");
            if(FOLDER.equals(f.mime())) {
                if(!seenFolders.add(f.id())) return;
                FileInfo folder=new FileInfo(f.id(),key,f.name(),f.mime(),f.size(),f.version(),f.md5(),f.downloadable(),f.trashed(),f.driveId());
                List<FileInfo> children=new ArrayList<>(drive.children(folder));
                children.sort(Comparator.comparing(FileInfo::name).thenComparing(FileInfo::id));
                for(FileInfo c:children) walk(c,source,null,depth+1,false);
                return;
            }
            if("application/vnd.google-apps.shortcut".equals(f.mime())) throw new IllegalArgumentException("Drive shortcuts are not supported; share the target file/folder instead");
            if(f.mime()==null || f.mime().isBlank()) throw new UnsupportedMimeException();
            String type=switch(f.mime()) {
                case "image/jpeg","image/png","image/webp" -> "IMAGE";
                case "video/mp4","video/quicktime" -> "VIDEO";
                default -> DriveImageFormats.normalize(f.mime()) ? "IMAGE" : null;
            };
            if(type==null) {
                // A known audio peak sidecar is not a publishable media file. Report it, never upload it.
                if(!root && "application/octet-stream".equals(f.mime()) && f.name().toLowerCase(Locale.ROOT).endsWith(".pek")) {
                    ignored.add(f.id()+" | "+f.name()+" | audio peak sidecar"); return;
                }
                if(root||f.mime().startsWith("image/")||f.mime().startsWith("video/")||f.mime().equals("application/octet-stream"))
                    throw new UnsupportedMimeException();
                ignored.add(f.id()+" | "+f.name()+" | "+f.mime()); return;
            }
            if(!f.downloadable()) throw new IllegalArgumentException("Drive file lacks download permission");
            if(f.size()<1||f.version()==null||!f.version().matches("[0-9]+")||f.md5()==null||!f.md5().matches("(?i)[a-f0-9]{32}"))
                throw new MissingRevisionMetadata();
            long limit=type.equals("IMAGE")?limits.maxImage():limits.maxVideo();
            if (type.equals("IMAGE") && limit>CompanyMediaSizePolicy.TRANSPORT_IMAGE_MAX
                    && !CompanyThreadsImageOptimizer.supports(f.mime())) limit=CompanyMediaSizePolicy.THREADS_IMAGE_MAX;
            if(f.size()>limit) throw new MediaSizeException(type,f.size(),limit);
            if(seenAssets.add("drive:"+f.id())) add(new Asset(source,f.id(),key,f.name(),f.mime(),f.size(),f.version(),f.md5(),type,null));
        }
    }
    public static void validateBytes(Asset a,byte[] b) {
        if(b.length!=a.size()) throw new AssetRetryException(DriveMediaRetryReason.SIZE_CHANGED);
        try {
            String hash=HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(b));
            if(!hash.equalsIgnoreCase(a.md5())) throw new AssetRetryException(DriveMediaRetryReason.CHECKSUM_CHANGED);
        } catch(java.security.NoSuchAlgorithmException ex){throw new IllegalStateException(ex);}
        boolean valid=switch(a.mime()) {
            case "image/jpeg", "image/png" -> jpegOrPng(a.mime(), b);
            case "image/webp" -> b.length>=12 && ascii(b,0,"RIFF") && ascii(b,8,"WEBP");
            case "video/mp4","video/quicktime" -> b.length>=12 && ascii(b,4,"ftyp");
            default -> DriveImageFormats.valid(a.mime(),b);
        };
        // Bytes already passed length and MD5 checks; a bad signature is a definite row-local rejection.
        if(!valid && DriveImageFormats.normalize(a.mime())) throw new UnsupportedMimeException();
        if(!valid) throw new MediaSignatureException();
    }
    // Only reconcile JPEG/PNG within the same image upload route. Metadata remains
    // authoritative for revision, size policy and mapping keys; never rewrite it.
    private static boolean jpegOrPng(String declared, byte[] b) {
        String actual=jpegOrPngSignature(b);
        if(actual==null)return false;
        if(actual.equals(declared))return true;
        boolean jpeg="image/jpeg".equals(actual);
        // For a mismatched declaration require a bounded successful decode.
        try (var input=new javax.imageio.stream.MemoryCacheImageInputStream(new java.io.ByteArrayInputStream(b))) {
            var readers=javax.imageio.ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return false;
            var reader=readers.next();
            try {
                reader.setInput(input,true,true);
                String format=reader.getFormatName();
                if (!(jpeg ? "JPEG".equalsIgnoreCase(format) : "PNG".equalsIgnoreCase(format))) return false;
                int w=reader.getWidth(0), h=reader.getHeight(0);
                if (w<1 || h<1 || (long)w*h>24_000_000L) return false;
                var image=reader.read(0);
                if (image==null) return false;
                image.flush();
                return true;
            } finally { reader.dispose(); }
        } catch (java.io.IOException | RuntimeException ex) { return false; }
    }

    /** Signature only, never sufficient proof for upload. Existing validation
     * separately checks checksum, size and bounded decode for declaration mismatch. */
    static String jpegOrPngSignature(byte[] b) {
        if(b.length>=3 && (b[0]&255)==255 && (b[1]&255)==216 && (b[2]&255)==255)
            return "image/jpeg";
        if(b.length>=8 && Arrays.equals(Arrays.copyOf(b,8),new byte[]{(byte)137,80,78,71,13,10,26,10}))
            return "image/png";
        return null;
    }

    private static boolean ascii(byte[] bytes,int offset,String s) {
        for(int i=0;i<s.length();i++) if(bytes[offset+i]!=(byte)s.charAt(i)) return false; return true;
    }
}
