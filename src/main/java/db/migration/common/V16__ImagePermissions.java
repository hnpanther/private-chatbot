package db.migration.common;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Lets groups store the image and scan permissions. The check name comes from V11.
 * H2 and PostgreSQL may report that name in different case.
 */
public class V16__ImagePermissions extends BaseJavaMigration {

    private static final String ALLOWED = """
            'CHAT_USE', 'CHAT_VIEW_CITATIONS', 'CHAT_THINKING_TOGGLE', 'CHAT_ADVANCED_TOOLS',
            'CHAT_COPY_REPLY', 'CHAT_COPY_CODE', 'CHAT_DOWNLOAD_VISUAL', 'CHAT_ATTACH_FILE',
            'CHAT_DOWNLOAD_ATTACHMENT', 'CHAT_ATTACH_IMAGE', 'CHAT_VIEW_IMAGE_THUMBNAIL',
            'CHAT_DOWNLOAD_IMAGE', 'CHAT_VIEW_OCR_TEXT', 'CHAT_USE_IMAGE_OCR', 'CHAT_USE_IMAGE_VISION',
            'DEPT_MANAGE_CHATBOTS', 'DEPT_MANAGE_DOCUMENTS',
            'ADMIN_ALL_DEPARTMENTS', 'ADMIN_MANAGE_USERS', 'ADMIN_MANAGE_DEPARTMENTS',
            'ADMIN_MANAGE_API_KEYS', 'ADMIN_MANAGE_SETTINGS', 'ADMIN_AUDIT_CHATS',
            'ADMIN_MANAGE_ATTACHMENTS'
            """;

    @Override
    public void migrate(Context context) throws Exception {
        var connection = context.getConnection();
        String product = connection.getMetaData().getDatabaseProductName();
        String query = product != null && product.toLowerCase().contains("h2")
                ? "SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS "
                + "WHERE UPPER(TABLE_NAME) = 'ROLE_PERMISSIONS' AND CONSTRAINT_TYPE = 'CHECK'"
                : "SELECT constraint_name FROM information_schema.table_constraints "
                + "WHERE table_name = 'role_permissions' AND constraint_type = 'CHECK'";
        List<String> names = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(query)) {
            while (rows.next()) {
                names.add(rows.getString(1));
            }
        }
        try (Statement statement = connection.createStatement()) {
            for (String name : names) {
                statement.execute("ALTER TABLE role_permissions DROP CONSTRAINT " + name);
            }
            statement.execute("ALTER TABLE role_permissions ADD CONSTRAINT role_permissions_known CHECK (permission IN ("
                    + ALLOWED + "))");
        }
    }
}
