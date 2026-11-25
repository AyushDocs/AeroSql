# SQLite Statement Grammar (AeroSQL Parser)

The parser is `personal.projects.sqlite.parser.SqlParser`, a recursive-descent parser
implemented against the context-free grammar below. Statements are tokenized by
`Lexer` (identifiers, numbers, strings, and the punctuation the grammar needs), then
parsed into AST nodes: `Statement` subtypes (`CreateTableStatement`, `CreateIndexStatement`,
`SelectStatement`, `InsertStatement`, `UpdateStatement`, `DeleteStatement`, `DropTableStatement`,
`DropIndexStatement`) and `Expr` nodes for WHERE expressions.

`SqlParser.parse(String sql)` returns the statements in source order; `;` separators
between statements are allowed. A `SqlParseException` is thrown when the input cannot
be parsed. Keywords are matched case-insensitively and are lexed as identifiers.

## Grammar

```
Statement        := CreateTable | CreateIndex | Select | Insert | Update | Delete | Drop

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

Select           := "SELECT" ["DISTINCT"] Projection "FROM" TableName ["WHERE" OrExpr]
                    ["ORDER" "BY" OrderItem ("," OrderItem)*]
                    ["LIMIT" Integer ["OFFSET" Integer | "," Integer]]
Projection       := ("*" | Identifier) ("," ("*" | Identifier))*
                    (identifiers are case-insensitive; "rowid" is a valid projection item)
OrderItem        := Identifier ["ASC" | "DESC"]

Insert           := "INSERT" "INTO" TableName
                    ["(" Identifier ("," Identifier)* ")"]
                    "VALUES" "(" Value ("," Value)* ")"
                    ("," "(" Value ("," Value)* ")")*     ; one tuple per "VALUES (...)" — multi-row VALUES
Value            := STRING | NUMBER | "NULL" | ["+" | "-"] NUMBER

Update           := "UPDATE" TableName "SET" Assignment ("," Assignment)* ["WHERE" OrExpr]
Assignment       := Identifier "=" Operand
Delete           := "DELETE" "FROM" TableName ["WHERE" OrExpr]
Drop             := "DROP" ("TABLE" TableName ["IF" "EXISTS"] | "INDEX" IndexName ["IF" "EXISTS"])

OrExpr           := AndExpr ("OR" AndExpr)*
AndExpr          := NotExpr ("AND" NotExpr)*
NotExpr          := "NOT" NotExpr | "(" OrExpr ")" | ComparisonExpr
ComparisonExpr   := Operand
                    ("IS" ["NOT"] "NULL"
                     | ["NOT"] "LIKE" Operand
                     | ["NOT"] "IN" "(" Operand ("," Operand)* ")"
                     | ["NOT"] "BETWEEN" Operand "AND" Operand
                     | RelOp Operand)
Operand          := Literal | Column
Literal          := STRING | NUMBER | "NULL" | ["+" | "-"] NUMBER
Column           := Identifier      ; resolves to the table column or "rowid"
RelOp            := "=" | "!=" | "<>" | "<" | "<=" | ">" | ">="
```

## Notes

- Execution is driven by the parsed AST: `Database.execute(Statement)` and
  `AeroSQL.runCommand(String)` parse first and dispatch to the command registered for
  the statement's command name (`CREATE`, `SELECT`, `INSERT`, `UPDATE`, `DELETE`,
  `DROP`). Non-SQL input (e.g. `.tables`) falls back to the legacy command dispatch.
- WHERE comparisons use SQLite's comparison rules: Long/Double compare numerically,
  other types compare as strings (`operand.toString()`).
- Three-valued logic: any comparison involving NULL is false; `NULL IN (...)` and
  `NULL BETWEEN` are false as well (negated forms too).
- `ORDER BY` accepts `rowid` as a key and numbers compare numerically (NULL first,
  ascending; text otherwise). `LIMIT n` plus `OFFSET m`, or the legacy `LIMIT n, m`
  form, are accepted.
- `SELECT DISTINCT` deduplicates rows on the projected values (for `SELECT *` the
  displayed `rowid` participates in the key, mirroring SQLite where star rows are
  rowid-unique).
- Engine semantics that the grammar does not cover (e.g. free-list reuse, page-level
  details, index column mapping for UPDATE/DELETE) live in `BTreeWriter`; `DROP`
  removes `sqlite_master` entries without a free list today.
