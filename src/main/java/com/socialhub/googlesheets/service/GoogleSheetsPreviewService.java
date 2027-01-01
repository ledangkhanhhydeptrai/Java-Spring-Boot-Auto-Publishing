package com.socialhub.googlesheets.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.oauth2.GoogleCredentials;
import com.socialhub.media.drive.WorkspaceGoogleIdentityService;
import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.socialhub.googlesheets.service.GoogleSheetsReadGuard.Operation;
import com.socialhub.googlesheets.service.GoogleSheetsReadGuard.Quota;

@Service
public class GoogleSheetsPreviewService {
    private static final String READONLY_SCOPE =
            "https://www.googleapis.com/auth/spreadsheets.readonly";
    private static final Pattern SHEET_URL = Pattern.compile(
            "^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})" +
                    "(?:[/\\?#].*)?$");
    // Bounded A1 notation, optional tab name. Supports e.g. A1:H30 or 'Bảng 1'!A1:H30.
    private static final Pattern RANGE = Pattern.compile(
            "^(?:(?:'[^'\\r\\n]{1,80}'|[A-Za-z0-9 _-]{1,80})!)?" +
                    "([A-Za-z]{1,2})([1-9][0-9]{0,5}):([A-Za-z]{1,2})([1-9][0-9]{0,5})$");
    private static final int MAX_ROWS = 200;
    // Internal direct-import scan only. The interactive preview API remains capped at 200.
    public static final int DIRECT_IMPORT_SCAN_ROWS = 500;
    private static final int MAX_COLUMNS = 26;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final ObjectMapper mapper;
    private final WorkspaceGoogleIdentityService identities;
    private final GoogleSheetsReadGuard readGuard;

    public GoogleSheetsPreviewService(ObjectMapper mapper, WorkspaceGoogleIdentityService identities,
                                      GoogleSheetsReadGuard readGuard) {
        this.mapper = mapper;
        this.identities = identities;
        this.readGuard = readGuard;
    }

    public GoogleSheetsDto.Preview preview(UUID workspace, GoogleSheetsDto.PreviewRequest request) {
        return readValues(workspace, request, MAX_ROWS, MAX_COLUMNS);
    }

    /** Server-side import reader only; never exposed as an expanded interactive preview. */
    public GoogleSheetsDto.Preview directImportScan(UUID workspace, GoogleSheetsDto.PreviewRequest request) {
        return readValues(workspace, request, DIRECT_IMPORT_SCAN_ROWS, 13);
    }

    /** Internal company mapping reader. Intentionally excludes column D (credentials).
     * One complete A:C snapshot; a truncated response must never authorize an account. */
    public List<List<String>> companyAccountSettings(UUID workspace, String url) {
        return companyValues(workspace,url,"'Cài đặt'!A:C",3,Operation.ACCOUNT_SETTINGS);
    }
    /** Approval-only snapshot to avoid traversing thousands of unused grid rows. */
    public List<List<String>> companyApprovalColumn(UUID workspace,String url,String tab) {
        if(tab==null || tab.isBlank() || tab.length()>80 || tab.contains("'") || tab.contains("\r") || tab.contains("\n"))
            throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid company tab");
        return companyValues(workspace,url,"'"+tab+"'!G:G",1,Operation.APPROVAL_COLUMN);
    }
    /** Internal, quota-guarded prefix: G approval and L/M outcome, before a candidate row.
     * A single read, never a public expanded preview. */
    public List<List<String>> companyOrderPrefix(UUID workspace,String url,String tab,int beforeRow) {
        if(tab==null || tab.isBlank() || tab.length()>80 || tab.contains("'") || tab.contains("\r") || tab.contains("\n") || beforeRow<3)
            throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid company order prefix");
        return companyValues(workspace,url,"'"+tab+"'!G1:M"+(beforeRow-1),7,Operation.APPROVAL_COLUMN);
    }
    private List<List<String>> companyValues(UUID workspace,String url,String range,int columns,Operation operation) {
        String id=spreadsheetId(url);
        String endpoint="https://sheets.googleapis.com/v4/spreadsheets/"+id+"/values/"
                +encode(range)+"?valueRenderOption=FORMATTED_VALUE&majorDimension=ROWS";
        try {
            var response=sendRead(workspace,endpoint,info->boundedCompanyBody(8*1024*1024),operation);
            {
                if(response.statusCode()==401 || response.statusCode()==403)
                    throw readFailure(workspace,response,operation);
                if(response.statusCode()==400 || response.statusCode()==404)
                    throw new ApiException(HttpStatus.CONFLICT,"ACCOUNT_SETTINGS_UNAVAILABLE");
                if(response.statusCode()!=200)
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"ACCOUNT_SETTINGS_UNAVAILABLE");
                JsonNode root=mapper.readTree(response.body());
                if(root==null) throw new ApiException(HttpStatus.CONFLICT,"ACCOUNT_SETTINGS_INVALID");
                JsonNode values=root.path("values");
                if(!values.isArray()) throw new ApiException(HttpStatus.CONFLICT,"ACCOUNT_SETTINGS_INVALID");
                List<List<String>> rows=new ArrayList<>();
                for(JsonNode row:values) {
                    if(!row.isArray() || row.size()>columns) throw new ApiException(HttpStatus.CONFLICT,"ACCOUNT_SETTINGS_INVALID");
                    List<String> cells=new ArrayList<>();
                    row.forEach(cell->cells.add(cell.asText("")));
                    rows.add(List.copyOf(cells));
                }
                return List.copyOf(rows);
            }
        } catch(InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"ACCOUNT_SETTINGS_INTERRUPTED");
        } catch(IOException ex) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"ACCOUNT_SETTINGS_UNAVAILABLE");
        }
    }

    /** Reject oversized bodies before buffering them in memory. */
    public static HttpResponse.BodySubscriber<byte[]> boundedCompanyBody(int limit) {
        var delegate=HttpResponse.BodySubscribers.ofByteArray();
        return new HttpResponse.BodySubscriber<>() {
            private java.util.concurrent.Flow.Subscription subscription;
            private long received;
            private boolean done;
            @Override public java.util.concurrent.CompletionStage<byte[]> getBody(){return delegate.getBody();}
            @Override public void onSubscribe(java.util.concurrent.Flow.Subscription value){
                subscription=value;delegate.onSubscribe(value);
            }
            @Override public void onNext(List<java.nio.ByteBuffer> chunks){
                if(done) return;
                for(var chunk:chunks) received+=chunk.remaining();
                if(received>limit){
                    done=true;subscription.cancel();delegate.onError(new IOException("Company values response too large"));return;
                }
                delegate.onNext(chunks);
            }
            @Override public void onError(Throwable error){if(!done){done=true;delegate.onError(error);}}
            @Override public void onComplete(){if(!done){done=true;delegate.onComplete();}}
        };
    }

    private GoogleSheetsDto.Preview readValues(UUID workspace, GoogleSheetsDto.PreviewRequest request,
                                              int maxRows, int maxColumns) {
        String spreadsheetId = spreadsheetId(request.spreadsheetUrl());
        String range = request.range() == null || request.range().isBlank()
                ? "A1:H30" : request.range().trim();
        Matcher match = RANGE.matcher(range);
        if (!match.matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "Invalid A1 range; example: A1:H30 or 'Sheet 1'!A1:H30");
        }
        int startCol = col(match.group(1));
        int endCol = col(match.group(3));
        int startRow = Integer.parseInt(match.group(2));
        int endRow = Integer.parseInt(match.group(4));
        if (endRow < startRow || endRow - startRow + 1 > maxRows ||
                endCol < startCol || endCol > maxColumns) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    maxRows == MAX_ROWS
                            ? "Preview supports at most 200 rows and columns A..Z per request"
                            : "Direct import scan supports at most 500 rows and columns A..M per request");
        }

        String endpoint = "https://sheets.googleapis.com/v4/spreadsheets/"
                + spreadsheetId + "/values/" + encode(range)
                + "?valueRenderOption=FORMATTED_VALUE&majorDimension=ROWS";
        try {
            HttpResponse<String> response = sendRead(workspace, endpoint,
                    HttpResponse.BodyHandlers.ofString(), Operation.VALUES);
            if (response.statusCode() == 403) {
                throw readFailure(workspace,response,Operation.VALUES);
            }
            if (response.statusCode() == 404) {
                throw new ApiException(HttpStatus.NOT_FOUND,
                        "Google Sheet or tab/range not found (check URL and range)");
            }
            if (response.statusCode() == 400) {
                throw new ApiException(HttpStatus.BAD_REQUEST,
                        "Invalid Google Sheets range/tab; verify the tab name and A1 notation");
            }
            if (response.statusCode() == 429 || response.statusCode() >= 500) {
                throw upstreamUnavailable(response.statusCode());
            }
            if (response.statusCode() != 200) {
                throw new ApiException(HttpStatus.BAD_GATEWAY,
                        "Google Sheets API request failed (HTTP " + response.statusCode() + ")");
            }

            JsonNode values = mapper.readTree(response.body()).path("values");
            List<GoogleSheetsDto.SheetRow> rows = new ArrayList<>();
            if (values.isArray()) {
                int number = startRow;
                for (JsonNode row : values) {
                    List<String> cells = new ArrayList<>();
                    if (row.isArray()) row.forEach(cell -> cells.add(cell.asText("")));
                    rows.add(new GoogleSheetsDto.SheetRow(number++, List.copyOf(cells)));
                }
            }
            return new GoogleSheetsDto.Preview(spreadsheetId, range, rows.size(), List.copyOf(rows));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Google Sheets request interrupted");
        } catch (IOException ex) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Unable to reach or parse Google Sheets API response");
        }
    }

    /**
     * Resolve the exact URL gid, never the first tab by default. Read-only metadata request.
     */
    public String tabNameForGid(UUID workspace, String url, String gid) {
        long numeric = checkedGid(gid);
        return exactTab(readMetadata(workspace, url), numeric);
    }

    /** Read the document title using the same workspace-scoped Google identity. */
    public String documentTitleForTab(UUID workspace, String url, int gid, String expectedTab) {
        JsonNode metadata = readMetadata(workspace, url);
        if (!expectedTab.equals(exactTab(metadata, gid)))
            throw new ApiException(HttpStatus.BAD_REQUEST, "Tên tab đã thay đổi, vui lòng kiểm tra lại link Sheet.");
        return metadata.path("properties").path("title").asText("");
    }

    public record GridBounds(int rowCount, int columnCount) {}
    public record TabGrid(String tabName, GridBounds bounds) {}

    /** One fresh API snapshot for both the exact gid and grid bounds; no authorization cache. */
    public TabGrid tabGridForGid(UUID workspace, String url, String gid) {
        long numeric = checkedGid(gid);
        return tabGrid(readMetadata(workspace, url), numeric);
    }

    static TabGrid tabGrid(JsonNode metadata, long gid) {
        String tab = exactTab(metadata, gid);
        return new TabGrid(tab, boundsFromMetadata(metadata, tab));
    }

    private static long checkedGid(String gid) {
        if (gid == null || !gid.matches("[0-9]{1,10}"))
            throw new ApiException(HttpStatus.BAD_REQUEST, "Gid của tab Google Sheets không hợp lệ.");
        long numeric = Long.parseLong(gid);
        if (numeric > Integer.MAX_VALUE || !Long.toString(numeric).equals(gid))
            throw new ApiException(HttpStatus.BAD_REQUEST, "Gid của tab Google Sheets không hợp lệ.");
        return numeric;
    }

    /** Read actual grid dimensions so direct import can scan sparse rows safely. */
    public GridBounds gridBounds(UUID workspace, String url, String tab, String gid) {
        JsonNode metadata = readMetadata(workspace, url);
        if (gid != null) {
            if (!gid.matches("[0-9]{1,10}"))
                throw new ApiException(HttpStatus.BAD_REQUEST, "Invalid Sheet gid");
            long numeric = Long.parseLong(gid);
            if (numeric > Integer.MAX_VALUE || !Long.toString(numeric).equals(gid)
                    || !tab.equals(exactTab(metadata, numeric)))
                throw new ApiException(HttpStatus.BAD_REQUEST, "URL gid and selected tab differ");
        }
        return boundsFromMetadata(metadata, tab);
    }

    private static GridBounds boundsFromMetadata(JsonNode metadata, String tab) {
        GridBounds found = null;
        for (JsonNode sheet : metadata.path("sheets")) {
            JsonNode props = sheet.path("properties");
            if (!tab.equals(props.path("title").asText(""))) continue;
            JsonNode grid = props.path("gridProperties");
            int rows = grid.path("rowCount").asInt(0), columns = grid.path("columnCount").asInt(0);
            if (found != null || !"GRID".equals(props.path("sheetType").asText("")) || rows < 1 || columns < 8)
                throw new ApiException(HttpStatus.BAD_REQUEST, "Invalid Sheet grid or missing required columns");
            found = new GridBounds(rows, columns);
        }
        if (found == null) throw new ApiException(HttpStatus.NOT_FOUND, "Selected Sheet tab not found");
        return found;
    }

    private JsonNode readMetadata(UUID workspace, String url) {
        String id = spreadsheetId(url);
        String endpoint = "https://sheets.googleapis.com/v4/spreadsheets/" + id
                + "?fields=" + encode("properties(title),sheets(properties(sheetId,title,sheetType,gridProperties(rowCount,columnCount)))");
        try {
            var response = sendRead(workspace, endpoint, HttpResponse.BodyHandlers.ofString(), Operation.METADATA);
            if (response.statusCode() == 403) throw readFailure(workspace,response,Operation.METADATA);
            if (response.statusCode() == 404)
                throw new ApiException(HttpStatus.NOT_FOUND, "Không tìm thấy Google Sheets.");
            if (response.statusCode() == 429 || response.statusCode() >= 500)
                throw upstreamUnavailable(response.statusCode());
            if (response.statusCode() != 200)
                throw new ApiException(HttpStatus.BAD_GATEWAY, "Không đọc được metadata Google Sheets.");
            return mapper.readTree(response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Đọc metadata Google Sheets bị gián đoạn.");
        } catch (IOException ex) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "Không đọc được metadata Google Sheets.");
        }
    }

    private ApiException readFailure(UUID workspace,HttpResponse<?> response,Operation operation) {
        return GoogleSheetsReadFailure.report(mapper,response.body(),workspace,
                identities.workspaceIdentityEnabled(workspace),operation.name(),response.statusCode());
    }

    /** Every physical preview GET consumes a permit; no publisher POST is retried here. */
    private <T> HttpResponse<T> sendRead(UUID workspace, String endpoint, HttpResponse.BodyHandler<T> handler,
                                         Operation operation) throws IOException, InterruptedException {
        var scope = new GoogleSheetsReadGuard.Scope(workspace, identities.workspaceIdentityEnabled(workspace));
        readGuard.check(scope, operation);
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + readToken(workspace))
                .header("Accept", "application/json")
                .GET().build();
        readGuard.admit(scope, operation);
        HttpResponse<T> response = http.send(request, handler);
        int status = response.statusCode();
        Quota quota = status == 429 ? quotaKind(mapper, response.body()) : Quota.UNKNOWN;
        long retryAfter = status == 429 || status == 503 ? GoogleSheetsReadGuard.retryAfterMillis(
                response.headers().firstValue("Retry-After").orElse(null), Instant.now()) : 0;
        readGuard.observe(scope, operation, status, quota, retryAfter);
        readGuard.deferUpstream(scope,operation,status);
        if(status==401 && operation!=Operation.ACCOUNT_SETTINGS && operation!=Operation.APPROVAL_COLUMN)
            readFailure(workspace,response,operation);
        return response;
    }

    /** Trust only a structured, explicit quota-limit name. Never log provider body. */
    public static Quota quotaKind(ObjectMapper mapper, Object body) {
        try {
            JsonNode root;
            if (body instanceof String text && text.length() <= 16_384) root = mapper.readTree(text);
            else if (body instanceof byte[] bytes && bytes.length <= 16_384) root = mapper.readTree(bytes);
            else return Quota.UNKNOWN;
            if (root == null) return Quota.UNKNOWN;
            boolean user = false, project = false;
            for (JsonNode detail : root.path("error").path("details")) {
                String limit = detail.path("metadata").path("quota_limit").asText("")
                        .toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
                if (limit.contains("peruser")) user = true;
                else if (limit.contains("perproject")) project = true;
            }
            return user ? Quota.USER : project ? Quota.PROJECT : Quota.UNKNOWN;
        } catch (IOException | RuntimeException ignored) { return Quota.UNKNOWN; }
    }

    private static ApiException upstreamUnavailable(int status) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                status == 429
                        ? "Google Sheets API vượt hạn mức đọc (HTTP 429); hệ thống đang chờ trước khi thử lại."
                        : "Google Sheets API tạm thời không khả dụng (HTTP " + status + ").");
    }

    static String exactTab(JsonNode response, long gid) {
        String found = null;
        for (JsonNode sheet : response.path("sheets")) {
            JsonNode props = sheet.path("properties");
            JsonNode key = props.path("sheetId");
            if (!key.isIntegralNumber() || key.asLong() != gid) continue;
            String title = props.path("title").asText("");
            if (found != null || !"GRID".equals(props.path("sheetType").asText(""))
                    || title.isBlank() || title.length() > 80 || title.contains("'")
                    || title.contains("\n") || title.contains("\r") || !title.equals(title.trim())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "Tên hoặc loại tab không được hỗ trợ bởi bộ đọc Sheet hiện tại.");
            }
            found = title;
        }
        if (found == null)
            throw new ApiException(HttpStatus.NOT_FOUND, "Không tìm thấy đúng tab gid trong Google Sheets.");
        return found;
    }

    private String readToken(UUID workspace) {
        java.util.Objects.requireNonNull(workspace, "Workspace required");
        if (identities.workspaceIdentityEnabled(workspace)) return identities.workspaceSheetToken(workspace, false);
        try {
            GoogleCredentials credentials = GoogleCredentials.getApplicationDefault()
                    .createScoped(List.of(READONLY_SCOPE));
            // Do not log or expose this token. Refresh managed by the Google Auth library.
            credentials.refreshIfExpired();
            if (credentials.getAccessToken() == null) {
                credentials.refresh();
            }
            return credentials.getAccessToken().getTokenValue();
        } catch (IOException ex) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Google credentials unavailable; verify GOOGLE_APPLICATION_CREDENTIALS on the Spring Boot process");
        }
    }

    private static String spreadsheetId(String url) {
        if (url == null || url.length() > 2048) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Valid Google Sheets URL is required");
        }
        Matcher match = SHEET_URL.matcher(url.trim());
        if (!match.matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "Paste a valid Google Sheets URL (including account-specific /u/N/ links)");
        }
        return match.group(1);
    }

    private static int col(String text) {
        int result = 0;
        for (char c : text.toUpperCase(java.util.Locale.ROOT).toCharArray()) {
            result = result * 26 + c - 'A' + 1;
        }
        return result;
    }

    private static String encode(String part) {
        return URLEncoder.encode(part, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
