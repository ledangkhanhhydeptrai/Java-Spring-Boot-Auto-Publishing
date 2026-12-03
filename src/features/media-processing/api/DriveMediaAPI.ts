import { fetchBaseResponse } from "../../../services/fetchBaseResponse";
import type {
  DriveMediaSources,
  DriveMediaConfirmation,
  DriveMediaConvertRequest,
  DriveMediaResult,
  DriveMediaBatchRequest,
  DriveMediaBatchResult
} from "../types/driveMedia.types";

const base = (workspaceId: string) =>
  `/api/workspaces/${encodeURIComponent(workspaceId)}/drive-media`;
const rowBase = (workspaceId: string, connectionId: string, row: number) =>
  `${base(workspaceId)}/sheet/${encodeURIComponent(connectionId)}/rows/${encodeURIComponent(String(row))}`;

// Request-specific limits only; do not modify the shared HTTP client.
const PREVIEW_TIMEOUT = 120_000;
const CONVERT_TIMEOUT = 300_000;

export const DriveMediaAPI = {
  inspect: (workspaceId: string, sources: DriveMediaSources) =>
    fetchBaseResponse<DriveMediaResult>(`${base(workspaceId)}/inspect`, {
      method: "POST", data: { first: sources.first, second: sources.second ?? "", confirmUpload: false }, timeout: PREVIEW_TIMEOUT
    }),
  preview: (workspaceId: string, sources: DriveMediaSources) =>
    fetchBaseResponse<DriveMediaResult>(`${base(workspaceId)}/preview`, {
      method: "POST", data: { first: sources.first, second: sources.second ?? "", confirmUpload: false }, timeout: PREVIEW_TIMEOUT
    }),
  // Backend accepts direct conversion only for plans with at most 10 assets.
  convert: (workspaceId: string, request: DriveMediaConvertRequest) =>
    fetchBaseResponse<DriveMediaResult>(`${base(workspaceId)}/convert`, {
      method: "POST", data: request, timeout: CONVERT_TIMEOUT
    }),
  // Start at cursor 0, then use nextCursor from a successful response.
  // Do not parallelize batches or advance a failed cursor.
  convertBatch: (workspaceId: string, request: DriveMediaBatchRequest) =>
    fetchBaseResponse<DriveMediaBatchResult>(`${base(workspaceId)}/convert-batch`, {
      method: "POST", data: request, timeout: CONVERT_TIMEOUT
    }),
  previewRow: (workspaceId: string, connectionId: string, row: number) =>
    fetchBaseResponse<DriveMediaResult>(`${rowBase(workspaceId, connectionId, row)}/preview`, {
      method: "POST", data: { confirmUpload: false }, timeout: PREVIEW_TIMEOUT
    }),
  convertRow: (workspaceId: string, connectionId: string, row: number, request: DriveMediaConfirmation) =>
    fetchBaseResponse<DriveMediaResult>(`${rowBase(workspaceId, connectionId, row)}/convert`, {
      method: "POST", data: request, timeout: CONVERT_TIMEOUT
    })
};
