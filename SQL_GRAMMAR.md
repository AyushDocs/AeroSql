# SQLite Statement Grammar (AeroSQL Parser)

The parser is `personal.projects.sqlite.parser.SqlParser`, a recursive-descent parser
implemented against the context-free grammar below. Statements are tokenized by
`Lexer` (identifiers, numbers, strings, and the punctuation the grammar needs), then
parsed into AST nodes: `Statement` subtypes (`CreateTableStatement`, `CreateIndexStatement`,
`SelectStatement`, `InsertStatement`) and `Expr` nodes for WHERE expressions.

`SqlParser.parse(String sql)` returns the statements in source order; `;` separators
between statements are allowed. A `SqlParseException` is thrown when the input cannot
be parsed. Keywords are matched case-insensitively and are lexed as identifiers.

## Grammar

```
Statement        := CreateTable | CreateIndex | Select | Insert

CreateTable      := "CREATE" "TABLE" ["IF" "NOT" "EXISTS"] TableName "("
                    ColumnDef ("," ColumnDef)* ")"

ColumnDef        := Identifier [TypeName] [ColumnConstraint]*
ColumnConstraint := "PRIMARY" "KEY"
                  | "NOT" "NULL"
                  | "UNIQUE"
                  | "CHECK" "(" ... ")"
                  | "DEFAULT" Value
                  | "COLLATE" Name
                  | "AUTOINCREMENT"
                  | "FOREIGN" "KEY" [ "(" Identifier ("," Identifier)* ")" ]
                      [ "REFERENCES" TableName "(" Identifier ("," Identifier)* ")" ]

CreateIndex      := "CREATE" ["UNIQUE"] "INDEX" ["IF" "NOT" "EXISTS"] IndexName
                    "ON" TableName "(" Identifier ("," Identifier)* ")"

Select           := "SELECT" Projection "FROM" TableName ["WHERE" OrExpr]
Projection       := ("*" | Identifier) ("," ("*" | Identifier))*

Insert           := "INSERT" "INTO" TableName
                    ["(" Identifier ("," Identifier)* ")"]
                    "VALUES" "(" Value ("," Value)* ")"
Value            := STRING | NUMBER | "NULL" | ["+" | "-"] NUMBER

OrExpr           := AndExpr ("OR" AndExpr)*
AndExpr          := NotExpr ("AND" NotExpr)*
NotExpr          := "NOT" NotExpr | ComparisonExpr
ComparisonExpr   := Operand
                    ("IS" ["NOT"] "NULL"
                     | ["NOT"] "LIKE" Operand
                     | RelOp Operand)
Operand          := Literal | Column
Literal          := STRING | NUMBER | "NULL" | ["+" | "-"] NUMBER
RelOp            := "=" | "!=" | "<>" | "<" | "<=" | ">" | ">="
```

## Notes

- Execution is driven by the parsed AST: `Database.execute(Statement)` and
  `AeroSQL.runCommand(String)` parse first and dispatch to the command registered for
  the statement's command name (`CREATE`, `SELECT`, `INSERT`). Non-SQL input (e.g.
  `.tables`) falls back to the legacy command dispatch.
- In WHERE expressions, an identifier on the left of a comparison is a column; on
  the right it is a string literal (matching the legacy parser's behavior).
