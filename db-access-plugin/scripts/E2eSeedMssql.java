import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * Seeds the SQL Server E2E database. Run via JDK single-file source launch:
 *   java -cp mssql-jdbc.jar scripts/E2eSeedMssql.java "jdbc:sqlserver://host:1433;encrypt=false;trustServerCertificate=true" sa PASSWORD
 */
public class E2eSeedMssql {

    public static void main(String[] args) throws Exception {
        String url = args[0];
        String user = args[1];
        String pass = args[2];
        try (Connection c = DriverManager.getConnection(url + ";databaseName=master", user, pass)) {
            try (Statement st = c.createStatement()) {
                ResultSet rs = st.executeQuery("SELECT name FROM sys.databases WHERE name = 'db_access_test'");
                boolean exists = rs.next();
                rs.close();
                if (!exists) {
                    st.executeUpdate("CREATE DATABASE db_access_test");
                }
            }
            c.setCatalog("db_access_test");
            try (Statement st = c.createStatement()) {
                st.executeUpdate("IF OBJECT_ID('dbo.users') IS NULL CREATE TABLE users ("
                        + "id INT IDENTITY(1,1) PRIMARY KEY, name NVARCHAR(50) NOT NULL, "
                        + "email NVARCHAR(100), created_at DATETIME2 DEFAULT SYSDATETIME())");
                st.executeUpdate("IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = 'idx_name' "
                        + "AND object_id = OBJECT_ID('dbo.users')) CREATE INDEX idx_name ON users(name)");
                st.executeUpdate("IF OBJECT_ID('dbo.audit_log') IS NULL CREATE TABLE audit_log ("
                        + "id INT IDENTITY(1,1) PRIMARY KEY, msg NVARCHAR(200))");
                st.executeUpdate("IF OBJECT_ID('dbo.longtext_t') IS NULL CREATE TABLE longtext_t ("
                        + "id INT PRIMARY KEY, body NVARCHAR(MAX))");
                st.executeUpdate("IF NOT EXISTS (SELECT 1 FROM sys.extended_properties "
                        + "WHERE major_id = OBJECT_ID('dbo.users') AND minor_id = 0 AND name = 'MS_Description') "
                        + "EXEC sys.sp_addextendedproperty @name=N'MS_Description', @value=N'E2E test users', "
                        + "@level0type=N'SCHEMA', @level0name=N'dbo', @level1type=N'TABLE', @level1name=N'users'");

                ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM users");
                rs.next();
                int n = rs.getInt(1);
                rs.close();
                if (n == 0) {
                    st.executeUpdate("WITH seq AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM seq WHERE n < 250) "
                            + "INSERT INTO users (name, email) "
                            + "SELECT 'user_' + CAST(n AS NVARCHAR(10)), 'user' + CAST(n AS NVARCHAR(10)) + '@test.local' "
                            + "FROM seq OPTION (MAXRECURSION 300)");
                }
                st.executeUpdate("IF NOT EXISTS (SELECT 1 FROM longtext_t WHERE id = 1) "
                        + "INSERT INTO longtext_t (id, body) VALUES (1, REPLICATE(CAST('x' AS NVARCHAR(MAX)), 3000))");
            }
            System.out.println("MSSQL E2E seed OK");
        }
    }
}