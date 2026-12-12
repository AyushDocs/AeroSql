package personal.projects.sqlite.parser;

public sealed interface Statement
        permits CreateTableStatement, CreateIndexStatement, SelectStatement, InsertStatement,
        UpdateStatement, DeleteStatement, DropTableStatement, DropIndexStatement {

    String commandName();
}
