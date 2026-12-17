
package com.socialhub.excelimport.service.interfaces;

import com.socialhub.excelimport.dto.ExcelImportDto;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

public interface ExcelImportService {

    ExcelImportDto.View importExcel(
            UUID workspaceId,
            MultipartFile file,
            UUID socialAccountId,
            LocalTime publishTime
    );

    /** Internal entry point for the fingerprint-checked Google Sheets controller. */
    ExcelImportDto.View importDirectSheet(
            UUID workspaceId, MultipartFile file, UUID socialAccountId,
            LocalTime publishTime, int confirmedRows
    );

    /** Internal registered Threads Company Sheet import; no publishing jobs. */
    ExcelImportDto.View importCompanyThreadsSheet(UUID workspaceId, MultipartFile file,
            UUID socialAccountId, LocalTime publishTime, int confirmedRows);

    /** Internal company A:Y adapter, only for a registered Fanpage source. No jobs. */
    ExcelImportDto.View importCompanyFanpageSheet(UUID workspaceId, MultipartFile file,
            UUID socialAccountId, LocalTime publishTime, int confirmedRows);

    /** Company Group DRAFTs use the source binding, not an unrelated Page/Threads account. */
    ExcelImportDto.View importCompanyGroupSheet(UUID workspaceId, MultipartFile file,
            LocalTime publishTime, int confirmedRows);

    List<ExcelImportDto.View> list(UUID workspaceId);

    ExcelImportDto.View detail(
            UUID workspaceId,
            UUID importId
    );
}
