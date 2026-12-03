import { useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import {
  AlertTriangle,
  CheckCircle2,
  Eye,
  LoaderCircle,
  Square,
  Table2,
  Video,
  Image as ImageIcon,
  FileText
} from "lucide-react";
import { DriveMediaAPI } from "../../media-processing/api/DriveMediaAPI";
import type { DriveMediaResult } from "../../media-processing/types/driveMedia.types";
import { useGoogleSheetsPreview } from "../hooks/useGoogleSheetsPreview";
import GoogleSheetsReadinessPanel from "./GoogleSheetsReadinessPanel";
import type {
  GoogleSheetsPreview,
  GoogleSheetsRow
} from "../types/googleSheets.types";
import {
  auditGoogleSheetsRows,
  isValidHttpsUrl,
  mediaKind,
  type AuditPost,
  type GoogleSheetsAudit
} from "../utils/googleSheetsAudit";

interface Props {
  workspaceId: string;
}
type Snapshot = {
  mode: "single" | "full";
  rows: GoogleSheetsRow[];
  range: string;
  batches: number;
  spreadsheetId: string;
  accountTabRows: GoogleSheetsRow[];
  accountTabError: string;
};
type ScanProgress = {
  completedBatches: number;
  returnedRows: number;
  currentRange: string;
};

const HEADERS = [
  "A · STT",
  "B · Nội dung",
  "C · Topic",
  "D · Ảnh 1",
  "E · Ảnh 2"
];
const DEFAULT_RANGE = "'Trang tính1'!A1:E5";
const BATCH_SIZE = 200;
const MAX_SCAN_ROWS = 2000; // Hard safety cap: never scan indefinitely.
const PAGE_SIZE = 25;
const INPUT_STYLE =
  "h-9 w-full rounded-md border border-white/10 bg-slate-950/80 px-3 text-xs text-white outline-none focus:border-cyan-400/70 disabled:opacity-50";
const BUTTON_STYLE =
  "inline-flex h-9 items-center justify-center gap-2 rounded-md px-3 text-xs font-semibold disabled:cursor-not-allowed disabled:opacity-40";

function errorMessage(error: unknown): string {
  if (error instanceof Error) return error.message;
  if (
    typeof error === "object" &&
    error !== null &&
    "message" in error &&
    typeof error.message === "string"
  ) {
    return error.message;
  }
  return "Không thể đọc Google Sheets. Kiểm tra URL, quyền Viewer và phạm vi ô.";
}

function extractTabPrefix(range: string): string | null {
  // Full scan reads A:E regardless of preview's manually chosen column interval.
  const match =
    /^(?:(('[^'\r\n]{1,80}'|[A-Za-z0-9 _-]{1,80})!))?[A-Za-z]{1,2}[1-9][0-9]*:[A-Za-z]{1,2}[1-9][0-9]*$/.exec(
      range.trim()
    );
  return match ? (match[1] ?? "") : null;
}

function SingleMediaPreview({
  value,
  rowNumber, workspaceId
}: {
  value: string;
  rowNumber: number;
  workspaceId: string;
}) {
  const [failed, setFailed] = useState(false);
  const kind = mediaKind(value);
  const [plan, setPlan] = useState<DriveMediaResult | null>(null);
  const [result, setResult] = useState<DriveMediaResult | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");
  const running = useRef(false);
  const drive = kind === "link" && /^https:\/\/(?:www\.)?drive\.google\.com\//i.test(value);
  async function inspect() {
    if (running.current) return;
    running.current = true; setBusy(true); setPlan(null); setResult(null); setNotice("");
    try {
      const response = await DriveMediaAPI.inspect(workspaceId, { first: value });
      if (!response.success || !response.data?.preview || !response.data.items.length) throw new Error("Không có media hợp lệ");
      setPlan(response.data);
    } catch (error) { setNotice(errorMessage(error)); }
    finally { running.current = false; setBusy(false); }
  }
  async function convert() {
    if (!plan || running.current || plan.items.length > 10 || !window.confirm("Upload media sang Cloudinary? Không thay đổi Sheet hoặc tạo job.")) return;
    running.current = true; setBusy(true); setNotice("");
    try {
      const response = await DriveMediaAPI.convert(workspaceId, { first: value, fingerprint: plan.fingerprint, confirmUpload: true });
      if (!response.success || response.data?.preview !== false || response.data.fingerprint !== plan.fingerprint || response.data.items.length !== plan.items.length || !response.data.items.every(x => x.publicUrl)) throw new Error("Kết quả convert chưa đầy đủ");
      setResult(response.data);
    } catch (error) { setNotice(errorMessage(error)); }
    finally { running.current = false; setBusy(false); }
  }
  if (kind === "empty") return <span className="text-slate-600">—</span>;
  if (!isValidHttpsUrl(value)) {
    return (
      <span className="break-all text-rose-300" title="URL không hợp lệ">
        URL không hợp lệ: {value}
      </span>
    );
  }

  const label =
    kind === "video" ? "Mở video" : kind === "image" ? "Mở ảnh" : "Mở tệp";
  return (
    <div className="flex max-w-44 flex-col items-start gap-1">
      {kind === "image" && !failed && (
        <img
          src={value}
          alt={`Ảnh tại dòng ${rowNumber}`}
          loading="lazy"
          onError={() => setFailed(true)}
          className="h-20 w-24 rounded border border-white/10 object-cover"
        />
      )}
      {kind === "video" && !failed && (
        <video
          src={value}
          controls
          muted
          playsInline
          preload="none"
          onError={() => setFailed(true)}
          aria-label={`Video tại dòng ${rowNumber}`}
          className="h-24 w-32 rounded border border-white/10 bg-black object-contain"
        />
      )}
      {kind === "link" && !drive && (
        <span className="text-xs text-amber-300">
          Chưa nhận diện định dạng media
        </span>
      )}
      {drive && <div className="space-y-1 text-xs">
        <p className="text-amber-300">Google Drive — {plan ? "đã kiểm tra metadata" : "chưa kiểm tra quyền và MIME"}</p>
        <button type="button" disabled={busy} onClick={() => void inspect()} className="text-cyan-300 underline disabled:opacity-50">{busy ? "Đang xử lý..." : "Kiểm tra Drive"}</button>
        {plan && <>
          <p>{plan.items.filter(x => x.type === "IMAGE").length} ảnh · {plan.items.filter(x => x.type === "VIDEO").length} video</p>
          <p>{plan.ignored.length} mục bỏ qua</p>
          {plan.items.length <= 10 && !result && <button type="button" disabled={busy} onClick={() => void convert()} className="text-emerald-300 underline disabled:opacity-50">Convert Cloudinary</button>}
          {plan.items.length > 10 && <p>Dùng Trung tâm Media để convert theo batch.</p>}
        </>}
        {result && <button type="button" onClick={() => { void navigator.clipboard.writeText(result.items.map(x => x.publicUrl).join("\n")).then(() => setNotice("Đã copy URL; chưa ghi vào Sheet.")).catch(() => setNotice("Không thể copy URL")); }} className="text-cyan-300 underline">Copy URL Cloudinary</button>}
        {notice && <p role="status" className="break-words text-amber-300">{notice}</p>}
      </div>}
      {failed && (
        <span className="text-xs text-rose-300">
          Không tải được media trong trình duyệt
        </span>
      )}
      <a
        href={value}
        target="_blank"
        rel="noopener noreferrer"
        className="break-all text-xs text-cyan-300 hover:underline"
      >
        {label}
      </a>
    </div>
  );
}

function Metric({
  label,
  value,
  emphasize = false
}: {
  label: string;
  value: number | string;
  emphasize?: boolean;
}) {
  return (
    <div className="rounded-md border border-white/10 bg-slate-950/60 px-3 py-2">
      <p className="text-[11px] text-slate-400">{label}</p>
      <p
        className={`mt-1 font-mono text-base font-semibold ${emphasize ? "text-emerald-300" : "text-slate-100"}`}
      >
        {value}
      </p>
    </div>
  );
}

function MediaCell({ value, rowNumber, workspaceId }: { value: string; rowNumber: number; workspaceId: string }) {
  const urls = value
    .split(/\r\n|\n|\r/)
    .map((url) => url.trim())
    .filter(Boolean);
  if (!urls.length) return <span className="text-slate-600">—</span>;
  return (
    <div className="flex flex-col gap-2">
      {urls.map((url, index) => (
        <SingleMediaPreview
          key={`${workspaceId}:${index}:${url}`}
          value={url}
          rowNumber={rowNumber}
          workspaceId={workspaceId}
        />
      ))}
    </div>
  );
}

function MediaType({ kind }: { kind: AuditPost["kind"] }) {
  if (kind === "MIXED") return <span className="text-cyan-200">MIXED</span>;
  if (kind === "VIDEO") {
    return (
      <span className="inline-flex items-center gap-1 rounded bg-orange-400/10 px-1.5 py-0.5 text-orange-200">
        <Video size={12} /> VIDEO
      </span>
    );
  }
  if (kind === "REEL") {
    return (
      <span className="inline-flex items-center gap-1 rounded bg-violet-400/10 px-1.5 py-0.5 text-violet-200">
        <Video size={12} /> REEL
      </span>
    );
  }
  if (kind === "IMAGE") {
    return (
      <span className="inline-flex items-center gap-1 rounded bg-sky-400/10 px-1.5 py-0.5 text-sky-200">
        <ImageIcon size={12} /> IMAGE
      </span>
    );
  }
  if (kind === "TEXT") {
    return (
      <span className="inline-flex items-center gap-1 rounded bg-emerald-400/10 px-1.5 py-0.5 text-emerald-200">
        <FileText size={12} /> TEXT
      </span>
    );
  }
  return <span className="text-amber-300">Chưa rõ</span>;
}

export default function GoogleSheetsPreviewPanel({ workspaceId }: Props) {
  const [spreadsheetUrl, setSpreadsheetUrl] = useState("");
  const [range, setRange] = useState(DEFAULT_RANGE);
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [error, setError] = useState("");
  const [readingAll, setReadingAll] = useState(false);
  const [progress, setProgress] = useState<ScanProgress | null>(null);
  const [selectedGroup, setSelectedGroup] = useState("ALL");
  const [selectedKind, setSelectedKind] = useState("ALL");
  const [selectedFinding, setSelectedFinding] = useState("ALL");
  const [page, setPage] = useState(1);
  const requestNumber = useRef(0);
  const mutation = useGoogleSheetsPreview();

  // Invalidate an in-flight scan when this Workspace-scoped component unmounts.
  useEffect(
    () => () => {
      requestNumber.current += 1;
    },
    []
  );

  const audit: GoogleSheetsAudit | null = useMemo(
    () =>
      snapshot?.mode === "full" ? auditGoogleSheetsRows(snapshot.rows) : null,
    [snapshot]
  );

  const filteredRows = useMemo(() => {
    if (snapshot === null) return [];
    const postRows: AuditPost[] =
      audit?.posts ??
      snapshot.rows.map((row) => ({
        rowNumber: row.rowNumber,
        cells: row.cells,
        code: null,
        group: null,
        kind: "UNKNOWN" as const,
        findings: []
      }));
    return postRows.filter(
      (row) =>
        (selectedGroup === "ALL" || row.group === selectedGroup) &&
        (selectedKind === "ALL" || row.kind === selectedKind) &&
        (selectedFinding === "ALL" ||
          (selectedFinding === "ISSUES" && row.findings.length > 0) ||
          (selectedFinding === "CLEAN" && row.findings.length === 0))
    );
  }, [audit, snapshot, selectedGroup, selectedKind, selectedFinding]);

  const pageCount = Math.max(1, Math.ceil(filteredRows.length / PAGE_SIZE));
  const safePage = Math.min(page, pageCount);
  const visibleRows = filteredRows.slice(
    (safePage - 1) * PAGE_SIZE,
    safePage * PAGE_SIZE
  );
  const isBusy = readingAll || mutation.isPending;

  const resetResults = (): void => {
    requestNumber.current += 1;
    setSnapshot(null);
    setProgress(null);
    setError("");
    setPage(1);
    setSelectedGroup("ALL");
    setSelectedKind("ALL");
    setSelectedFinding("ALL");
    mutation.reset();
  };

  const previewOne = async (
    event: FormEvent<HTMLFormElement>
  ): Promise<void> => {
    event.preventDefault();
    if (isBusy || !workspaceId || !spreadsheetUrl.trim() || !range.trim())
      return;
    resetResults();
    const run = ++requestNumber.current;
    try {
      const response = await mutation.mutateAsync({
        workspaceId,
        request: { spreadsheetUrl: spreadsheetUrl.trim(), range: range.trim() }
      });
      if (requestNumber.current !== run) return;
      if (!response.success || response.data == null)
        throw new Error(
          response.message || "Không thể xem trước Google Sheets."
        );
      setSnapshot({
        mode: "single",
        rows: response.data.rows,
        range: response.data.range,
        batches: 1,
        spreadsheetId: response.data.spreadsheetId,
        accountTabRows: [],
        accountTabError: ""
      });
    } catch (reason: unknown) {
      if (requestNumber.current === run) setError(errorMessage(reason));
    }
  };

  const readAll = async (): Promise<void> => {
    if (isBusy || !workspaceId || !spreadsheetUrl.trim()) return;
    const prefix = extractTabPrefix(range);
    if (prefix === null) {
      setError(
        "Phạm vi A1 không hợp lệ; hãy dùng ví dụ 'Trang tính1'!A1:E5 để xác định tab."
      );
      return;
    }
    resetResults();
    const run = ++requestNumber.current;
    setReadingAll(true);
    const collected: GoogleSheetsRow[] = [];
    let completed = 0;
    let spreadsheetId = "";
    try {
      for (let start = 1; start <= MAX_SCAN_ROWS; start += BATCH_SIZE) {
        if (requestNumber.current !== run) return;
        const end = start + BATCH_SIZE - 1;
        // A:K includes optional schedule/status/link columns for read-only date checks.
        const currentRange = `${prefix}A${start}:L${end}`;
        setProgress({
          completedBatches: completed,
          returnedRows: collected.length,
          currentRange
        });
        const response = await mutation.mutateAsync({
          workspaceId,
          request: {
            spreadsheetUrl: spreadsheetUrl.trim(),
            range: currentRange
          }
        });
        if (requestNumber.current !== run) return;
        if (!response.success || response.data == null) {
          throw new Error(response.message || `Không thể đọc ${currentRange}`);
        }
        const block: GoogleSheetsPreview = response.data;
        if (spreadsheetId && spreadsheetId !== block.spreadsheetId) {
          throw new Error(
            "Google Sheets trả về hai spreadsheetId khác nhau trong một lần quét."
          );
        }
        spreadsheetId = block.spreadsheetId;
        if (
          block.rows.length > BATCH_SIZE ||
          block.returnedRows !== block.rows.length
        ) {
          throw new Error(`Backend trả số dòng không khớp tại ${currentRange}`);
        }
        // Prevent duplicate/overlapping rows from being silently accepted.
        if (
          block.rows.some((row) => row.rowNumber < start || row.rowNumber > end)
        ) {
          throw new Error(
            `Backend trả rowNumber ngoài phạm vi ${currentRange}`
          );
        }
        collected.push(...block.rows);
        completed++;
        setProgress({
          completedBatches: completed,
          returnedRows: collected.length,
          currentRange
        });

        // A short batch means the requested range extends past the last populated row.
        if (block.returnedRows < BATCH_SIZE) {
          // Second tab contains optional account/group lookup data. Failure here does
          // not invalidate successful full read; mapping UI will show a warning.
          let accountTabRows: GoogleSheetsRow[] = [];
          let accountTabError = "";
          try {
            const meta = await mutation.mutateAsync({
              workspaceId,
              request: {
                spreadsheetUrl: spreadsheetUrl.trim(),
                range: "'TAI_KHOAN_10'!A1:K100"
              }
            });
            if (requestNumber.current !== run) return;
            if (
              meta.success &&
              meta.data &&
              meta.data.spreadsheetId === spreadsheetId
            ) {
              accountTabRows = meta.data.rows;
            } else
              accountTabError =
                meta.message || "Tab hoặc dữ liệu không sẵn sàng";
          } catch (metaReason: unknown) {
            if (requestNumber.current !== run) return;
            accountTabError = errorMessage(metaReason);
          }
          if (requestNumber.current !== run) return;
          setSnapshot({
            mode: "full",
            rows: collected,
            range: `${prefix}A1:L${end}`,
            batches: completed,
            spreadsheetId,
            accountTabRows,
            accountTabError
          });
          return;
        }
      }
      // Do NOT claim the sheet is fully read when we hit our safety cap.
      throw new Error(
        `Đã đạt giới hạn an toàn ${MAX_SCAN_ROWS} dòng, chưa xác nhận hết Sheet. Không dùng dữ liệu này để Import.`
      );
    } catch (reason: unknown) {
      if (requestNumber.current === run) {
        setError(
          `${errorMessage(reason)} Đã đọc ${collected.length} dòng trước khi dừng; chưa xác nhận dữ liệu toàn bộ.`
        );
      }
    } finally {
      if (requestNumber.current === run) setReadingAll(false);
    }
  };

  const cancelScan = (): void => {
    requestNumber.current += 1;
    setReadingAll(false);
    setProgress(null);
    setError(
      "Đã yêu cầu dừng. Request hiện tại có thể hoàn thành, nhưng sẽ không đọc lô tiếp theo và không lưu kết quả."
    );
  };

  return (
    <section className="overflow-hidden rounded-lg border border-white/10 bg-slate-900/70">
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-white/10 bg-white/3 px-4 py-3">
        <div className="flex items-center gap-2.5">
          <Table2 size={18} className="text-emerald-400" />
          <div>
            <h2 className="text-sm font-semibold text-white">
              Google Sheets · Xem trước & Kiểm tra toàn bộ
            </h2>
            <p className="text-xs text-slate-400">
              Chỉ đọc API Preview. Không Import, không tạo Job, không đăng bài.
            </p>
          </div>
        </div>
        <span className="rounded-full border border-emerald-400/30 bg-emerald-400/10 px-2 py-1 text-xs font-medium text-emerald-300">
          READ ONLY
        </span>
      </div>

      <form
        onSubmit={(event) => void previewOne(event)}
        className="space-y-3 p-4"
      >
        <div className="grid gap-3 lg:grid-cols-[minmax(0,1fr)_245px]">
          <label className="block min-w-0 space-y-1.5">
            <span className="text-xs font-medium text-slate-300">
              URL Google Sheets
            </span>
            <input
              type="url"
              value={spreadsheetUrl}
              disabled={isBusy}
              required
              onChange={(event) => {
                setSpreadsheetUrl(event.target.value);
                resetResults();
              }}
              placeholder="https://docs.google.com/spreadsheets/d/.../edit"
              className={INPUT_STYLE}
            />
          </label>
          <label className="block min-w-0 space-y-1.5">
            <span className="text-xs font-medium text-slate-300">
              Phạm vi Preview (tối đa 200 dòng)
            </span>
            <input
              type="text"
              value={range}
              disabled={isBusy}
              required
              onChange={(event) => {
                setRange(event.target.value);
                resetResults();
              }}
              className={`${INPUT_STYLE} font-mono`}
            />
          </label>
        </div>

        <div className="flex flex-wrap items-center justify-between gap-3">
          <p className="text-xs text-slate-400">
            Đọc toàn bộ: tự quét A:K (gồm cột lịch nếu có) của tab từ phạm vi
            trên, mỗi lần 200 dòng, tối đa {MAX_SCAN_ROWS} dòng.
          </p>
          <div className="flex flex-wrap items-center gap-2">
            <button
              type="submit"
              disabled={
                isBusy ||
                !workspaceId ||
                !spreadsheetUrl.trim() ||
                !range.trim()
              }
              className={`${BUTTON_STYLE} bg-cyan-500 text-slate-950 hover:bg-cyan-400`}
            >
              {mutation.isPending && !readingAll ? (
                <LoaderCircle size={15} className="animate-spin" />
              ) : (
                <Eye size={15} />
              )}
              {mutation.isPending && !readingAll
                ? "Đang xem trước..."
                : "Kết nối & Xem trước"}
            </button>
            {!readingAll ? (
              <button
                type="button"
                disabled={
                  isBusy ||
                  !workspaceId ||
                  !spreadsheetUrl.trim() ||
                  !range.trim()
                }
                onClick={() => void readAll()}
                className={`${BUTTON_STYLE} bg-emerald-500 text-slate-950 hover:bg-emerald-400`}
              >
                <Table2 size={15} /> Đọc toàn bộ & Kiểm tra
              </button>
            ) : (
              <button
                type="button"
                onClick={cancelScan}
                className={`${BUTTON_STYLE} border border-amber-400/30 bg-amber-400/10 text-amber-200`}
              >
                <Square size={14} /> Dừng sau lô hiện tại
              </button>
            )}
          </div>
        </div>

        {readingAll && progress !== null && (
          <div
            role="status"
            className="rounded-md border border-cyan-400/20 bg-cyan-400/5 px-3 py-2 text-xs text-cyan-100"
          >
            <div className="flex items-center gap-2">
              <LoaderCircle size={14} className="animate-spin" />
              Đã xong {progress.completedBatches} lô · {progress.returnedRows}{" "}
              dòng · Đang đọc {progress.currentRange}
            </div>
            <div className="mt-2 h-1.5 overflow-hidden rounded-full bg-slate-800">
              <div
                className="h-full bg-cyan-400 transition-all"
                style={{
                  width: `${Math.min(100, (100 * progress.returnedRows) / 1001)}%`
                }}
              />
            </div>
          </div>
        )}
        {error && (
          <p
            role="alert"
            className="rounded-md border border-rose-400/30 bg-rose-500/10 px-3 py-2 text-xs text-rose-200"
          >
            {error}
          </p>
        )}

        {snapshot !== null && (
          <div className="space-y-3">
            <div
              role="status"
              className="flex items-center gap-2 rounded-md border border-emerald-400/20 bg-emerald-400/5 px-3 py-2 text-xs text-emerald-200"
            >
              <CheckCircle2 size={16} />
              {snapshot.mode === "full"
                ? `Đã quét đến cuối dữ liệu: ${snapshot.rows.length} dòng, ${snapshot.batches} lượt API. Chưa Import.`
                : `Đã đọc ${snapshot.rows.length} dòng · ${snapshot.range}. Chưa Import.`}
            </div>

            {audit !== null && (
              <>
                <div className="grid grid-cols-2 gap-2 md:grid-cols-4 xl:grid-cols-10">
                  <Metric label="Dòng dữ liệu" value={audit.posts.length} />
                  <Metric
                    label="Mã duy nhất"
                    value={audit.uniqueCodes}
                    emphasize
                  />
                  <Metric
                    label="Nhóm dữ liệu"
                    value={audit.groupCounts.length}
                  />
                  <Metric label="Mã trùng" value={audit.duplicateCodes} />
                  <Metric label="IMAGE" value={audit.imagePosts} />
                  <Metric label="VIDEO" value={audit.videoPosts} />
                  <Metric label="REEL" value={audit.reelPosts} />
                  <Metric label="TEXT" value={audit.textPosts} />
                  <Metric label="MIXED" value={audit.mixedPosts} />
                  <Metric label="Chưa rõ" value={audit.unknownPosts} />
                  <Metric
                    label="Lỗi / cảnh báo"
                    value={`${audit.errorCount} / ${audit.warningCount}`}
                  />
                </div>
                <div
                  className={`flex items-start gap-2 rounded-md border px-3 py-2 text-xs ${audit.structureValid ? "border-emerald-400/30 bg-emerald-500/5 text-emerald-200" : "border-amber-400/30 bg-amber-400/5 text-amber-200"}`}
                >
                  {audit.structureValid ? (
                    <CheckCircle2 size={16} className="shrink-0" />
                  ) : (
                    <AlertTriangle size={16} className="shrink-0" />
                  )}
                  <div>
                    {audit.structureValid
                      ? `Đã kiểm tra ${audit.expectedCount} bài theo số nhóm thực tế, không trùng mã. ${audit.warningCount > 0 ? `Còn ${audit.warningCount} cảnh báo loại bài/media cần xem riêng.` : "Không còn cảnh báo cú pháp."}`
                      : `Chưa đạt kiểm tra cấu trúc: ${audit.expectedCount} bài thực tế. Xem lỗi bên dưới.`}
                    <p className="mt-1 opacity-80">
                      Chỉ kiểm tra cú pháp URL media, không kiểm chứng HTTP 200
                      cho mọi tệp. Chưa đối chiếu Axx với Fanpage ID thật.
                    </p>
                  </div>
                </div>

                <div className="overflow-x-auto rounded-md border border-white/10">
                  <table className="w-full min-w-185 text-left text-xs">
                    <thead className="bg-slate-950/80 text-slate-300">
                      <tr>
                        <th className="px-3 py-2">Nhóm dữ liệu</th>
                        <th className="px-3 py-2">Số bài</th>
                        <th className="px-3 py-2">Số mã duy nhất</th>
                        <th className="px-3 py-2">Đối chiếu</th>
                      </tr>
                    </thead>
                    <tbody>
                      {audit.groupCounts.map((group) => (
                        <tr
                          key={group.group}
                          className="border-t border-white/10"
                        >
                          <td className="px-3 py-2 font-mono text-cyan-200">
                            {group.group}
                          </td>
                          <td className="px-3 py-2">{group.count}</td>
                          <td className="px-3 py-2">{group.expected}</td>
                          <td
                            className={`px-3 py-2 ${group.count === group.expected && group.missing === 0 ? "text-emerald-300" : "text-amber-300"}`}
                          >
                            {group.count === group.expected &&
                            group.missing === 0
                              ? "Đã đọc"
                              : "Cần kiểm tra"}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>

                {(audit.findings.length > 0 || audit.missingCodes > 0) && (
                  <div className="space-y-1 rounded-md border border-amber-400/20 bg-amber-400/5 p-3 text-xs">
                    <p className="font-semibold text-amber-200">
                      Các vấn đề cần kiểm tra
                    </p>
                    {audit.missingCodes > 0 && (
                      <p className="text-amber-100">
                        Thiếu {audit.missingCodes} mã:{" "}
                        {audit.sampleMissingCodes.join(", ")}
                        {audit.missingCodes > audit.sampleMissingCodes.length
                          ? "…"
                          : ""}
                      </p>
                    )}
                    {audit.findings.slice(0, 30).map((item, index) => (
                      <p
                        key={`${item.rowNumber}-${index}`}
                        className={
                          item.level === "error"
                            ? "text-rose-200"
                            : "text-amber-100"
                        }
                      >
                        Dòng {item.rowNumber} ·{" "}
                        {item.level === "error" ? "Lỗi" : "Cảnh báo"}:{" "}
                        {item.detail}
                      </p>
                    ))}
                    {audit.findings.length > 30 && (
                      <p className="text-slate-400">
                        Còn {audit.findings.length - 30} cảnh báo/lỗi khác. Lọc
                        “Có vấn đề” trong bảng bên dưới.
                      </p>
                    )}
                  </div>
                )}
              </>
            )}

            {audit !== null && snapshot?.mode === "full" && (
              <GoogleSheetsReadinessPanel
                key={snapshot.spreadsheetId}
                workspaceId={workspaceId}
                spreadsheetId={snapshot.spreadsheetId}
                spreadsheetUrl={spreadsheetUrl}
                tabName={
                  extractTabPrefix(snapshot.range)
                    ?.replace(/!$/, "")
                    .replace(/^'|'$/g, "") || ""
                }
                rows={snapshot.rows}
                accountTabRows={snapshot.accountTabRows}
                accountTabError={snapshot.accountTabError}
                audit={audit}
              />
            )}

            {audit !== null && (
              <div className="flex flex-wrap gap-2">
                <label className="text-xs text-slate-300">
                  Nhóm
                  <select
                    value={selectedGroup}
                    onChange={(event) => {
                      setSelectedGroup(event.target.value);
                      setPage(1);
                    }}
                    className={`${INPUT_STYLE} mt-1 min-w-32`}
                  >
                    <option value="ALL">Tất cả nhóm</option>
                    {audit.groupCounts.map((group) => (
                      <option key={group.group} value={group.group}>
                        {group.group}
                      </option>
                    ))}
                  </select>
                </label>
                <label className="text-xs text-slate-300">
                  Loại bài
                  <select
                    value={selectedKind}
                    onChange={(event) => {
                      setSelectedKind(event.target.value);
                      setPage(1);
                    }}
                    className={`${INPUT_STYLE} mt-1 min-w-32`}
                  >
                    <option value="ALL">Tất cả</option>
                    <option value="IMAGE">IMAGE</option>
                    <option value="VIDEO">VIDEO</option>
                    <option value="REEL">REEL</option>
                    <option value="TEXT">TEXT</option>
                    <option value="MIXED">MIXED</option>
                    <option value="UNKNOWN">Chưa rõ</option>
                  </select>
                </label>
                <label className="text-xs text-slate-300">
                  Đánh giá
                  <select
                    value={selectedFinding}
                    onChange={(event) => {
                      setSelectedFinding(event.target.value);
                      setPage(1);
                    }}
                    className={`${INPUT_STYLE} mt-1 min-w-32`}
                  >
                    <option value="ALL">Tất cả</option>
                    <option value="ISSUES">Có vấn đề</option>
                    <option value="CLEAN">Không có cảnh báo</option>
                  </select>
                </label>
              </div>
            )}

            <div className="max-h-117.5 overflow-auto rounded-md border border-white/10">
              <table className="w-full min-w-270 text-left text-xs">
                <thead className="sticky top-0 z-10 bg-slate-900 text-slate-300">
                  <tr>
                    <th className="w-14 px-3 py-2">Dòng</th>
                    {HEADERS.map((name) => (
                      <th key={name} className="min-w-36 px-3 py-2">
                        {name}
                      </th>
                    ))}
                  </tr>
                </thead>
                <tbody>
                  {visibleRows.map((row) => (
                    <tr
                      key={row.rowNumber}
                      className="border-t border-white/10 align-top text-slate-200"
                    >
                      <td className="px-3 py-2 font-mono text-slate-400">
                        {row.rowNumber}
                      </td>
                      {HEADERS.map((header, index) => (
                        <td
                          key={`${row.rowNumber}-${header}`}
                          className={
                            index === 1
                              ? "min-w-72 max-w-lg whitespace-pre-wrap px-3 py-2"
                              : "max-w-xs wrap-break-words px-3 py-2"
                          }
                        >
                          {index === 3 || index === 4 ? (
                            <MediaCell
                              key={`${row.rowNumber}:${index}:${row.cells[index] ?? ""}`}
                              value={row.cells[index] ?? ""}
                              rowNumber={row.rowNumber}
                              workspaceId={workspaceId}
                            />
                          ) : index === 2 && audit !== null ? (
                            <div className="space-y-1">
                              <MediaType kind={row.kind} />
                              <p>{row.cells[index] ?? ""}</p>
                              {row.findings.length > 0 && (
                                <p className="text-xs text-amber-300">
                                  {row.findings
                                    .map((finding) => finding.detail)
                                    .join(" · ")}
                                </p>
                              )}
                            </div>
                          ) : (
                            (row.cells[index] ?? "")
                          )}
                        </td>
                      ))}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-slate-400">
              <span>
                {filteredRows.length} dòng phù hợp · Trang {safePage}/
                {pageCount} · {PAGE_SIZE} dòng/trang
              </span>
              <div className="flex gap-2">
                <button
                  type="button"
                  disabled={safePage <= 1}
                  onClick={() => setPage((current) => Math.max(1, current - 1))}
                  className={`${BUTTON_STYLE} border border-white/10 text-slate-100`}
                >
                  Trước
                </button>
                <button
                  type="button"
                  disabled={safePage >= pageCount}
                  onClick={() =>
                    setPage((current) => Math.min(pageCount, current + 1))
                  }
                  className={`${BUTTON_STYLE} border border-white/10 text-slate-100`}
                >
                  Sau
                </button>
              </div>
            </div>
          </div>
        )}
      </form>
    </section>
  );
}
