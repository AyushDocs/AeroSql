package personal.projects.sqlite.commands;

import java.util.List;

import personal.projects.sqlite.domain.UserRow;
import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.exceptions.TableNotFoundException;
import personal.projects.sqlite.parser.SqlParser;

public class UserRepository {

    public static final String TABLE_NAME = "users";

    private static final String CREATE_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS users (id INTEGER, username TEXT, email TEXT)";

    private final Database database;

    public UserRepository(Database database) {
        this.database = database;
    }

    public void ensureTable() {
        CommandResult result = database.execute(SqlParser.parse(CREATE_TABLE_SQL).get(0));
        if (!result.success()) {
            throw new IllegalStateException("Failed to create users table: " + result.output());
        }
    }

    public boolean exists(long id) {
        BTreeReader reader = reader();
        TableSchema schema = resolveOrNull(reader);
        if (schema == null) {
            return false;
        }
        if (reader.readRowById(schema.rootPage(), id) != null) {
            return true;
        }
        return reader.readTable(schema.rootPage()).stream()
                .anyMatch(row -> row.columns().size() > 0
                        && row.columns().get(0) instanceof Number n && n.longValue() == id);
    }

    public void save(UserRow user) {
        TableSchema schema = TableSchema.resolve(reader(), TABLE_NAME);
        new BTreeWriter(database).insertRowWithId(schema.rootPage(), user.id(),
                List.<Object>of(user.id(), user.username(), user.email()));
    }

    public List<UserRow> findAll() {
        BTreeReader reader = reader();
        TableSchema schema = resolveOrNull(reader);
        if (schema == null) {
            return List.of();
        }
        return reader.readTable(schema.rootPage()).stream().map(this::toUserRow).toList();
    }

    private TableSchema resolveOrNull(BTreeReader reader) {
        try {
            return TableSchema.resolve(reader, TABLE_NAME);
        } catch (TableNotFoundException e) {
            return null;
        }
    }

    private UserRow toUserRow(BTreeReader.Row row) {
        List<Object> columns = row.columns();
        long id = columns.size() > 0 && columns.get(0) instanceof Number n
                ? n.longValue() : row.rowId();
        String username = columns.size() > 1 && columns.get(1) != null ? columns.get(1).toString() : "";
        String email = columns.size() > 2 && columns.get(2) != null ? columns.get(2).toString() : "";
        return new UserRow(id, username, email);
    }

    private BTreeReader reader() {
        return new BTreeReader(database.memoryMap(), database.pageSize());
    }
}
