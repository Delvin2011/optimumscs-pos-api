package com.optimumscs.pos.provisioning;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.regex.Pattern;

/**
 * T3-2: a customer database's two logins (docs/2026-11-26-customer-migrations.md, section 2), as the provisioning worker
 * makes them: the app login (db_datareader, db_datawriter, GRANT EXECUTE: what the running app uses) and the migration
 * login (db_owner). The local stack's scripts do the same for their own customers (Set-DatabaseLogin in _common.ps1).
 *
 * <p>Every statement can run again without harm: a login is created, or its password set again to the stored one; a user
 * and its rights are added only when missing. A password is only ever part of a statement sent to SQL Server, never of a
 * message, and is generated here ({@link #newPassword}) with no quote, so it can't end its string literal.
 */
public final class DatabaseLogins {
    /** Login names the worker makes: pos_&lt;slug with - as _&gt;_app and _migrate. */
    private static final Pattern LOGIN = Pattern.compile("[a-z][a-z0-9_]{2,127}");
    private static final String UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String LOWER = "abcdefghijkmnopqrstuvwxyz";
    private static final String DIGITS = "23456789";
    private static final String SYMBOLS = "-_.!#%+";
    private static final String ALL = UPPER + LOWER + DIGITS + SYMBOLS;
    private static final SecureRandom RANDOM = new SecureRandom();

    public enum Rights { APP, OWNER }

    private DatabaseLogins() {
    }

    /** 32 random characters with upper case, lower case, digits and symbols (SQL Server's policy), never a quote. */
    public static String newPassword() {
        var chars = new char[32];
        chars[0] = UPPER.charAt(RANDOM.nextInt(UPPER.length()));
        chars[1] = LOWER.charAt(RANDOM.nextInt(LOWER.length()));
        chars[2] = DIGITS.charAt(RANDOM.nextInt(DIGITS.length()));
        chars[3] = SYMBOLS.charAt(RANDOM.nextInt(SYMBOLS.length()));
        for (var i = 4; i < chars.length; i++) {
            chars[i] = ALL.charAt(RANDOM.nextInt(ALL.length()));
        }
        for (var i = chars.length - 1; i > 0; i--) {
            var j = RANDOM.nextInt(i + 1);
            var swap = chars[i];
            chars[i] = chars[j];
            chars[j] = swap;
        }
        return new String(chars);
    }

    /** Whether the server has this login (connected to master). */
    public static boolean exists(Connection master, String login) throws SQLException {
        try (var st = master.prepareStatement("SELECT CASE WHEN SUSER_ID(?) IS NULL THEN 0 ELSE 1 END")) {
            st.setString(1, checked(login));
            try (var rs = st.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    /**
     * Creates the login with this password, or sets its password again (connected to master). AZ-1: on Azure SQL, PASSWORD
     * only (it takes neither CHECK_POLICY, always on there, nor DEFAULT_DATABASE), and CREATE LOGIN must be the only
     * statement in its batch, so whether the login exists is asked first and one statement is sent.
     */
    public static void createOrReset(Connection master, String login, String password, String defaultDatabase, boolean azureSql)
            throws SQLException {
        var sql = azureSql ? azureSqlLoginSql(login, password, exists(master, login))
                : createOrResetSql(login, password, defaultDatabase);
        try (var st = master.createStatement()) {
            st.execute(sql);
        }
    }

    /** SQL Server: one batch that creates the login or sets its password again. */
    static String createOrResetSql(String login, String password, String defaultDatabase) {
        var literal = literal(login, password);
        return "IF SUSER_ID(N'" + login + "') IS NULL CREATE LOGIN [" + login + "] WITH PASSWORD = " + literal
                + ", CHECK_POLICY = ON, DEFAULT_DATABASE = [" + defaultDatabase.replace("]", "]]") + "]; "
                + "ELSE ALTER LOGIN [" + login + "] WITH PASSWORD = " + literal + ";";
    }

    /** AZ-2: Azure SQL: CREATE LOGIN alone in its batch (Azure SQL refuses it with anything else), or ALTER LOGIN. */
    static String azureSqlLoginSql(String login, String password, boolean exists) {
        var literal = literal(login, password);
        return (exists ? "ALTER" : "CREATE") + " LOGIN [" + login + "] WITH PASSWORD = " + literal;
    }

    private static String literal(String login, String password) {
        checked(login);
        if (password == null || password.length() < 8 || password.indexOf('\'') >= 0) {
            throw new IllegalArgumentException("login " + login + ": not a password the worker made");
        }
        return "N'" + password + "'";
    }

    /** The login's user in this database with its rights, added where missing (connected to the customer database). */
    public static void grant(Connection database, String login, Rights rights) throws SQLException {
        checked(login);
        var sql = new StringBuilder("IF USER_ID(N'" + login + "') IS NULL CREATE USER [" + login + "] FOR LOGIN [" + login + "]; ");
        if (rights == Rights.OWNER) {
            sql.append("IF IS_ROLEMEMBER('db_owner', N'").append(login).append("') = 0 ALTER ROLE db_owner ADD MEMBER [").append(login).append("];");
        } else {
            sql.append("IF IS_ROLEMEMBER('db_datareader', N'").append(login).append("') = 0 ALTER ROLE db_datareader ADD MEMBER [")
                    .append(login).append("]; ")
                    .append("IF IS_ROLEMEMBER('db_datawriter', N'").append(login).append("') = 0 ALTER ROLE db_datawriter ADD MEMBER [")
                    .append(login).append("]; ")
                    .append("GRANT EXECUTE TO [").append(login).append("];");
        }
        try (var st = database.createStatement()) {
            st.execute(sql.toString());
        }
    }

    private static String checked(String login) {
        if (login == null || !LOGIN.matcher(login).matches()) {
            throw new IllegalArgumentException("Not a login name the worker makes: " + login);
        }
        return login;
    }
}
