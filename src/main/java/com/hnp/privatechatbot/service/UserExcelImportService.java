package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.dto.UserCreateRequest;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.OtpMode;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.DepartmentRepository;
import com.hnp.privatechatbot.repository.RoleRepository;
import com.hnp.privatechatbot.util.OtpCryptoUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Offline bulk user import and sample workbook generator using Apache POI ({@code .xlsx}).
 *
 * <p>Validates every row independently (email syntax and uniqueness, mobile syntax and uniqueness,
 * username uniqueness with mobile fallback, department and role resolution, and caller privilege
 * hierarchy via {@link UserService#createUser(UserCreateRequest, String)}).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UserExcelImportService {

    /** Maximum number of user rows imported in a single workbook to prevent memory abuse. */
    static final int MAX_ROWS = 1_000;
    /** Maximum accepted workbook file size in bytes (5 MB). */
    static final long MAX_FILE_BYTES = 5L * 1024 * 1024;

    private static final List<String> HEADERS = List.of(
            "username", "full_name", "email", "mobile", "password",
            "login_type", "otp_mode", "departments", "roles"
    );

    private final UserService userService;
    private final DepartmentRepository departmentRepository;
    private final RoleRepository roleRepository;

    /** Summary of one bulk Excel import run. */
    public record ImportReport(int totalRows, int createdCount, List<String> errors) {
        public boolean hasErrors() {
            return !errors.isEmpty();
        }
    }

    /** Generates a ready-to-fill offline {@code .xlsx} template with headers, an example row, and instructions. */
    public byte[] buildTemplateWorkbook() {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet usersSheet = wb.createSheet("users");
            Font headerFont = wb.createFont();
            headerFont.setBold(true);
            CellStyle headerStyle = wb.createCellStyle();
            headerStyle.setFont(headerFont);

            Row header = usersSheet.createRow(0);
            for (int i = 0; i < HEADERS.size(); i++) {
                Cell cell = header.createCell(i);
                cell.setCellValue(HEADERS.get(i));
                cell.setCellStyle(headerStyle);
                usersSheet.setColumnWidth(i, 22 * 256);
            }

            Row sample = usersSheet.createRow(1);
            sample.createCell(0).setCellValue("09120000001");
            sample.createCell(1).setCellValue("علی رضایی");
            sample.createCell(2).setCellValue("ali.rezaei@company.local");
            sample.createCell(3).setCellValue("09120000001");
            sample.createCell(4).setCellValue("StrongPass123");
            sample.createCell(5).setCellValue("0");
            sample.createCell(6).setCellValue("NONE");
            sample.createCell(7).setCellValue("فناوری اطلاعات");
            sample.createCell(8).setCellValue("ROLE_USER");

            Sheet guide = wb.createSheet("guide");
            String[][] notes = {
                    {"Column", "Rule"},
                    {"username", "Optional: if left blank, normalized mobile number is used as username."},
                    {"full_name", "Required display name (3 to 150 characters)."},
                    {"email", "Required valid unique email address."},
                    {"mobile", "Required valid unique Iranian mobile number (e.g. 09123456789)."},
                    {"password", "Required for local accounts (min 8 chars). Leave blank for AD-only (2) or OTP-only."},
                    {"login_type", "0 = Any (AD or Local), 1 = Local only, 2 = Active Directory only."},
                    {"otp_mode", "NONE, SECOND_STEP, or ONLY."},
                    {"departments", "Optional department name(s) or English name(s), separated by semicolon (;) or comma (,)."},
                    {"roles", "Optional role name(s) or Persian display name(s) separated by semicolon (;). Defaults to ROLE_USER."}
            };
            for (int r = 0; r < notes.length; r++) {
                Row row = guide.createRow(r);
                row.createCell(0).setCellValue(notes[r][0]);
                row.createCell(1).setCellValue(notes[r][1]);
            }
            guide.setColumnWidth(0, 18 * 256);
            guide.setColumnWidth(1, 88 * 256);

            wb.write(out);
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("خطا در ساخت فایل نمونه اکسل.", ex);
        }
    }

    /**
     * Parses and imports users from an uploaded {@code .xlsx} workbook under {@code actorName}'s authority.
     * Each valid row is created through {@link UserService#createUser(UserCreateRequest, String)} so all
     * privilege-hierarchy, uniqueness, and password policies apply identically to manual user creation.
     */
    public ImportReport importUsers(MultipartFile file, String actorName) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("فایل اکسل انتخاب نشده است.");
        }
        String original = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().toLowerCase(Locale.ROOT);
        if (!original.endsWith(".xlsx")) {
            throw new IllegalArgumentException("فقط فایل اکسل با پسوند xlsx پشتیبانی می‌شود.");
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("حجم فایل اکسل نباید بیشتر از ۵ مگابایت باشد.");
        }

        Map<String, List<Department>> deptIndex = buildDepartmentIndex();
        Map<String, List<Role>> roleIndex = buildRoleIndex();
        Role defaultUserRole = roleRepository.findByName("ROLE_USER")
                .orElseThrow(() -> new IllegalStateException("نقش پیش‌فرض ROLE_USER یافت نشد."));

        DataFormatter formatter = new DataFormatter(Locale.ROOT);
        List<String> errors = new ArrayList<>();
        int processed = 0;
        int created = 0;

        try (InputStream in = file.getInputStream(); Workbook wb = new XSSFWorkbook(in)) {
            Sheet sheet = wb.getNumberOfSheets() > 0 ? wb.getSheetAt(0) : null;
            if (sheet == null || sheet.getPhysicalNumberOfRows() < 2) {
                throw new IllegalArgumentException("فایل اکسل خالی است یا هیچ ردیف کاربری ندارد.");
            }

            Map<String, Integer> columns = resolveColumns(sheet.getRow(0), formatter);
            if (!columns.containsKey("full_name") || (!columns.containsKey("username") && !columns.containsKey("mobile"))) {
                throw new IllegalArgumentException("ستون‌های الزامی (full_name و mobile/username) در ردیف اول اکسل یافت نشدند.");
            }

            int lastRow = Math.min(sheet.getLastRowNum(), MAX_ROWS);
            if (sheet.getLastRowNum() > MAX_ROWS) {
                errors.add("تعداد ردیف‌ها بیش از سقف مجاز (" + MAX_ROWS + ") است؛ فقط " + MAX_ROWS + " ردیف اول بررسی شدند.");
            }

            for (int rowIdx = 1; rowIdx <= lastRow; rowIdx++) {
                Row row = sheet.getRow(rowIdx);
                if (row == null || isRowBlank(row, formatter)) {
                    continue;
                }
                processed++;
                int displayRow = rowIdx + 1;
                try {
                    UserCreateRequest req = parseRow(row, columns, formatter, deptIndex, roleIndex, defaultUserRole);
                    userService.createUser(req, actorName);
                    created++;
                } catch (Exception ex) {
                    errors.add("ردیف " + displayRow + ": " + ex.getMessage());
                }
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Excel user import failed: actor={}, error={}", actorName, ex.getMessage());
            throw new IllegalArgumentException("خواندن فایل اکسل با خطا مواجه شد. لطفاً از فایل نمونه معتبر استفاده کنید.");
        }

        log.info("Excel user import finished: actor={}, total={}, created={}, errors={}",
                actorName, processed, created, errors.size());
        return new ImportReport(processed, created, errors);
    }

    private UserCreateRequest parseRow(Row row,
                                       Map<String, Integer> columns,
                                       DataFormatter formatter,
                                       Map<String, List<Department>> deptIndex,
                                       Map<String, List<Role>> roleIndex,
                                       Role defaultUserRole) {
        String rawUsername = cell(row, columns, "username", formatter);
        String fullName = cell(row, columns, "full_name", formatter);
        String rawEmail = cell(row, columns, "email", formatter);
        String rawMobile = cell(row, columns, "mobile", formatter);
        String password = cell(row, columns, "password", formatter);
        String rawLoginType = cell(row, columns, "login_type", formatter);
        String rawOtpMode = cell(row, columns, "otp_mode", formatter);
        String rawDepartments = cell(row, columns, "departments", formatter);
        String rawRoles = cell(row, columns, "roles", formatter);

        if (fullName.isBlank() || fullName.length() < 2 || fullName.length() > 150) {
            throw new IllegalArgumentException("نام و نام خانوادگی معتبر نیست.");
        }
        if (rawEmail.isBlank()) {
            throw new IllegalArgumentException("ایمیل الزامی است.");
        }
        String mobile = OtpCryptoUtil.normalizeMobile(rawMobile);
        if (mobile == null) {
            throw new IllegalArgumentException("شماره تلفن همراه معتبر الزامی است.");
        }
        String username = rawUsername.isBlank() ? mobile : rawUsername.trim();
        if (username.length() < 3 || username.length() > 100) {
            throw new IllegalArgumentException("نام کاربری باید بین ۳ تا ۱۰۰ نویسه باشد.");
        }

        int loginType = parseLoginType(rawLoginType);
        OtpMode otpMode = parseOtpMode(rawOtpMode);

        Set<Long> departmentIds = resolveDepartments(rawDepartments, deptIndex);
        Set<Long> roleIds = resolveRoles(rawRoles, roleIndex, defaultUserRole);

        UserCreateRequest req = new UserCreateRequest();
        req.setUsername(username);
        req.setFullName(fullName.trim());
        req.setEmail(rawEmail.trim());
        req.setMobile(mobile);
        req.setPassword(password.isBlank() ? null : password);
        req.setLoginType(loginType);
        req.setOtpMode(otpMode);
        req.setDepartmentIds(departmentIds);
        req.setRoleIds(roleIds);
        return req;
    }

    private int parseLoginType(String value) {
        if (value == null || value.isBlank()) return User.LOGIN_TYPE_ANY;
        String v = value.trim().toUpperCase(Locale.ROOT);
        return switch (v) {
            case "0", "ANY" -> User.LOGIN_TYPE_ANY;
            case "1", "LOCAL", "LOCAL_ONLY" -> User.LOGIN_TYPE_LOCAL_ONLY;
            case "2", "AD", "AD_ONLY" -> User.LOGIN_TYPE_AD_ONLY;
            default -> throw new IllegalArgumentException("نوع ورود نامعتبر است (مقادیر مجاز: 0، 1، 2): " + value);
        };
    }

    private OtpMode parseOtpMode(String value) {
        if (value == null || value.isBlank()) return OtpMode.NONE;
        try {
            return OtpMode.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("حالت OTP نامعتبر است (مقادیر مجاز: NONE، SECOND_STEP، ONLY): " + value);
        }
    }

    private Set<Long> resolveDepartments(String raw, Map<String, List<Department>> index) {
        Set<Long> ids = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) return ids;
        for (String token : raw.split("[;,،]+")) {
            String key = normalizeKey(token);
            if (key.isEmpty()) continue;
            List<Department> matches = index.getOrDefault(key, List.of());
            if (matches.isEmpty()) {
                throw new IllegalArgumentException("واحد سازمانی «" + token.trim() + "» یافت نشد.");
            }
            // Reject ambiguous leaf names when multiple branches share the same name (A27).
            if (matches.size() > 1) {
                String options = matches.stream().map(Department::getFullHierarchyName).collect(Collectors.joining(" / "));
                throw new IllegalArgumentException("نام واحد سازمانی «" + token.trim()
                        + "» مبهم است (مسیر کامل را وارد کنید): " + options);
            }
            ids.add(matches.getFirst().getId());
        }
        return ids;
    }

    private Set<Long> resolveRoles(String raw, Map<String, List<Role>> index, Role defaultUserRole) {
        Set<Long> ids = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            ids.add(defaultUserRole.getId());
            return ids;
        }
        for (String token : raw.split("[;,،]+")) {
            String key = normalizeKey(token);
            if (key.isEmpty()) continue;
            List<Role> matches = index.getOrDefault(key, List.of());
            if (matches.isEmpty()) {
                throw new IllegalArgumentException("گروه دسترسی «" + token.trim() + "» یافت نشد.");
            }
            if (matches.size() > 1) {
                String options = matches.stream().map(Role::getName).collect(Collectors.joining(" / "));
                throw new IllegalArgumentException("نام گروه دسترسی «" + token.trim()
                        + "» مبهم است (کد کامل گروه را وارد کنید): " + options);
            }
            ids.add(matches.getFirst().getId());
        }
        if (ids.isEmpty()) {
            ids.add(defaultUserRole.getId());
        }
        return ids;
    }

    private Map<String, List<Department>> buildDepartmentIndex() {
        Map<String, List<Department>> map = new HashMap<>();
        for (Department d : departmentRepository.findAll()) {
            if (d.getName() != null) addUniqueCandidate(map, normalizeKey(d.getName()), d);
            if (d.getNameEn() != null && !d.getNameEn().isBlank()) addUniqueCandidate(map, normalizeKey(d.getNameEn()), d);
            String fullPath = d.getFullHierarchyName();
            if (fullPath != null && !fullPath.isBlank()) addUniqueCandidate(map, normalizeKey(fullPath), d);
        }
        return map;
    }

    private Map<String, List<Role>> buildRoleIndex() {
        Map<String, List<Role>> map = new HashMap<>();
        for (Role r : roleRepository.findAll()) {
            if (r.getName() != null) {
                addUniqueCandidate(map, normalizeKey(r.getName()), r);
                if (r.getName().startsWith("ROLE_")) {
                    addUniqueCandidate(map, normalizeKey(r.getName().substring(5)), r);
                }
            }
            if (r.getDisplayName() != null && !r.getDisplayName().isBlank()) {
                addUniqueCandidate(map, normalizeKey(r.getDisplayName()), r);
            }
        }
        return map;
    }

    private static <T> void addUniqueCandidate(Map<String, List<T>> map, String key, T item) {
        if (key == null || key.isEmpty()) return;
        List<T> list = map.computeIfAbsent(key, k -> new ArrayList<>());
        if (!list.contains(item)) {
            list.add(item);
        }
    }

    private static Map<String, Integer> resolveColumns(Row headerRow, DataFormatter formatter) {
        Map<String, Integer> map = new HashMap<>();
        if (headerRow == null) return map;
        for (int c = 0; c < headerRow.getLastCellNum(); c++) {
            String raw = formatter.formatCellValue(headerRow.getCell(c));
            if (raw == null) continue;
            String key = raw.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
            switch (key) {
                case "username", "نام_کاربری" -> map.put("username", c);
                case "full_name", "fullname", "name", "نام_کامل", "نام_و_نام_خانوادگی" -> map.put("full_name", c);
                case "email", "ایمیل" -> map.put("email", c);
                case "mobile", "phone", "شماره_همراه", "موبایل" -> map.put("mobile", c);
                case "password", "رمز", "رمز_عبور" -> map.put("password", c);
                case "login_type", "logintype", "نوع_ورود" -> map.put("login_type", c);
                case "otp_mode", "otpmode", "otp" -> map.put("otp_mode", c);
                case "departments", "department", "واحد", "واحد_سازمانی" -> map.put("departments", c);
                case "roles", "role", "group", "گروه", "گروه_دسترسی" -> map.put("roles", c);
                default -> { /* ignore extra columns */ }
            }
        }
        return map;
    }

    private static String cell(Row row, Map<String, Integer> columns, String key, DataFormatter formatter) {
        Integer idx = columns.get(key);
        if (idx == null) return "";
        Cell c = row.getCell(idx);
        return c == null ? "" : formatter.formatCellValue(c).trim();
    }

    private static boolean isRowBlank(Row row, DataFormatter formatter) {
        for (int c = 0; c < row.getLastCellNum(); c++) {
            Cell cell = row.getCell(c);
            if (cell != null && !formatter.formatCellValue(cell).isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeKey(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT)
                .replace('\u064A', '\u06CC')
                .replace('\u0643', '\u06A9')
                .replaceAll("\\s+", " ");
    }
}
