package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Workspace staff labels only: never authorizes publishing or changes source/job state. */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sheet-assignees")
public class CompanySheetAssigneeController {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AccessService access;

    public CompanySheetAssigneeController(JdbcTemplate db, TransactionTemplate tx, AccessService access) {
        this.db = db;
        this.tx = tx;
        this.access = access;
    }

    public record Person(UUID id, String displayName) {}
    public record Binding(UUID sourceId, UUID assigneeId) {}
    public record Roster(List<Person> people, List<Binding> bindings) {}
    public record CreatePerson(String displayName) {}
    public record RenamePerson(String displayName, String expectedDisplayName) {}
    public record Assign(UUID assigneeId, UUID expectedAssigneeId, boolean clear) {}

    @GetMapping
    public Roster list(@PathVariable("workspaceId") UUID workspace) {
        access.admin(workspace);
        // A single statement gives a consistent roster and binding snapshot.
        var people = new LinkedHashMap<UUID, Person>();
        var bindings = new ArrayList<Binding>();
        db.query("""
            SELECT p.id, p.display_name, b.source_id
            FROM company_sheet_assignees p
            LEFT JOIN company_sheet_assignee_bindings b
              ON b.workspace_id=p.workspace_id AND b.assignee_id=p.id
              AND EXISTS(SELECT 1 FROM company_sheet_sources s WHERE s.id=b.source_id AND s.archived_at IS NULL)
            WHERE p.workspace_id=?
            ORDER BY lower(p.display_name), p.id, b.source_id
            """, rs -> {
                UUID id = rs.getObject("id", UUID.class);
                people.putIfAbsent(id, new Person(id, rs.getString("display_name")));
                UUID source = rs.getObject("source_id", UUID.class);
                if (source != null) bindings.add(new Binding(source, id));
            }, workspace);
        return new Roster(List.copyOf(people.values()), List.copyOf(bindings));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Person create(@PathVariable("workspaceId") UUID workspace, @RequestBody CreatePerson request) {
        access.admin(workspace);
        String name = normalizedName(request == null ? null : request.displayName());
        return mutate(workspace, () -> {
            var created = db.query("""
                INSERT INTO company_sheet_assignees(workspace_id, display_name) VALUES (?,?)
                ON CONFLICT DO NOTHING RETURNING id, display_name
                """, (rs, n) -> new Person(rs.getObject(1, UUID.class), rs.getString(2)), workspace, name);
            if (created.size() != 1) throw conflict("Tên người phụ trách đã tồn tại trong workspace.");
            return created.get(0);
        });
    }

    @PutMapping("/{assigneeId}")
    public Person rename(@PathVariable("workspaceId") UUID workspace,
                         @PathVariable("assigneeId") UUID id, @RequestBody RenamePerson request) {
        access.admin(workspace);
        if (request == null || request.expectedDisplayName() == null)
            throw bad("Thiếu tên hiện tại.");
        String name = normalizedName(request.displayName());
        try {
            return mutate(workspace, () -> {
                Person current = person(workspace, id);
                if (!current.displayName().equals(request.expectedDisplayName()))
                    throw conflict("Tên đã thay đổi. Tải lại danh sách.");
                db.update("UPDATE company_sheet_assignees SET display_name=? WHERE workspace_id=? AND id=?",
                    name, workspace, id);
                return new Person(id, name);
            });
        } catch (DuplicateKeyException duplicate) {
            throw conflict("Tên người phụ trách đã tồn tại trong workspace.");
        }
    }

    @PutMapping("/sources/{sourceId}")
    public Binding assign(@PathVariable("workspaceId") UUID workspace,
                          @PathVariable("sourceId") UUID source, @RequestBody Assign request) {
        access.admin(workspace);
        if (request == null || request.clear() != (request.assigneeId() == null))
            throw bad("Chọn người phụ trách hoặc xác nhận bỏ phân công.");
        return mutate(workspace, () -> {
            if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM company_sheet_sources WHERE workspace_id=? AND id=? AND archived_at IS NULL)
                """, Boolean.class, workspace, source)))
                throw new ApiException(HttpStatus.NOT_FOUND, "Không tìm thấy Sheet trong workspace.");
            var current = db.query("""
                SELECT assignee_id FROM company_sheet_assignee_bindings WHERE workspace_id=? AND source_id=?
                """, (rs, n) -> rs.getObject(1, UUID.class), workspace, source);
            UUID previous = current.isEmpty() ? null : current.get(0);
            if (!Objects.equals(previous, request.expectedAssigneeId()))
                throw conflict("Phân công Sheet đã thay đổi. Tải lại trước khi lưu.");
            UUID next = request.assigneeId();
            if (next == null) {
                db.update("DELETE FROM company_sheet_assignee_bindings WHERE workspace_id=? AND source_id=?",
                    workspace, source);
            } else {
                person(workspace, next);
                db.update("""
                    INSERT INTO company_sheet_assignee_bindings(workspace_id, source_id, assignee_id)
                    VALUES (?,?,?)
                    ON CONFLICT(workspace_id, source_id) DO UPDATE
                    SET assignee_id=excluded.assignee_id, assigned_at=now()
                    """, workspace, source, next);
            }
            return new Binding(source, next);
        });
    }

    private Person person(UUID workspace, UUID id) {
        var found = db.query("""
            SELECT id, display_name FROM company_sheet_assignees WHERE workspace_id=? AND id=?
            """, (rs, n) -> new Person(rs.getObject(1, UUID.class), rs.getString(2)), workspace, id);
        if (found.size() != 1) throw new ApiException(HttpStatus.NOT_FOUND, "Không tìm thấy người phụ trách trong workspace.");
        return found.get(0);
    }

    private <T> T mutate(UUID workspace, Supplier<T> operation) {
        try (var lease = MaintenanceGate.tryEnter()) {
            if (lease == null) throw conflict("Đang bảo trì; chưa lưu phân công.");
            return Objects.requireNonNull(tx.execute(status -> {
                db.execute("SET LOCAL lock_timeout='5s'");
                // Serialize this feature's metadata changes in one workspace only; no job locks.
                var locked = db.query("SELECT id FROM workspaces WHERE id=? FOR NO KEY UPDATE",
                    (rs, n) -> rs.getObject(1, UUID.class), workspace);
                if (locked.size() != 1) throw new ApiException(HttpStatus.NOT_FOUND, "Không tìm thấy workspace.");
                return operation.get();
            }));
        }
    }

    static String normalizedName(String raw) {
        if (raw == null || raw.codePoints().anyMatch(Character::isISOControl))
            throw bad("Tên người phụ trách không hợp lệ.");
        String name = Normalizer.normalize(raw.strip(), Normalizer.Form.NFC).replaceAll("(?U)\\s+", " ").strip();
        if (name.isBlank() || name.length() > 120) throw bad("Tên người phụ trách phải có từ 1 đến 120 ký tự.");
        return name;
    }

    private static ApiException bad(String message) { return new ApiException(HttpStatus.BAD_REQUEST, message); }
    private static ApiException conflict(String message) { return new ApiException(HttpStatus.CONFLICT, message); }
}
