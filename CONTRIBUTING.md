# Contributing to SqliteClone

First off, thanks for taking the time to contribute! ❤️

All types of contributions are welcome, from bug reports to new features.

## How to Contribute

### Reporting Bugs

- Use the GitHub Issue Tracker.
- Describe the bug and provide steps to reproduce.

### Suggesting Enhancements

- Open an issue to discuss the enhancement before starting work.

### Pull Requests

1. Fork the repository.
2. Create a new branch for your feature or fix.
3. Write clear, documented code.
4. Ensure all tests pass.
5. Submit a PR with a descriptive title and explanation.

## Development Setup

This project uses Java 21 and Maven.

```bash
# Clone the repository
git clone https://github.com/AyushDocs/SqliteClone.git

# Build the project
mvn clean package

# Run the project (multiple statements can be chained with ';')
mvn exec:java -Dexec.args="your_database.db .dbinfo"
mvn exec:java -Dexec.args="your_database.db CREATE TABLE t (id INTEGER); INSERT INTO t VALUES (1);"
```

## Styling

Please follow standard Java coding conventions.

Thank you!
