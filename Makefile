# SqliteClone Makefile

# Variables (expects Java 21+ on PATH or JAVA_HOME already set)
MVN = mvn
JAR = target/aerosql.jar

.PHONY: all build run test bench clean help

all: build

## build: Build the project and generate the JAR
build:
	$(MVN) -B package -DskipTests

## run: Run the application (Usage: make run ARGS="db.db .dbinfo")
run:
	@if [ ! -f $(JAR) ]; then $(MAKE) build; fi
	java -jar $(JAR) $(ARGS)

## dev: Run the application with techgrant.db for development
dev:
	$(MAKE) run ARGS="techgrant.db"

## test: Run unit tests
test:
	$(MVN) test

## bench: Benchmark against sqlite3 CLI (Usage: make bench ARGS="bench --runs=5 --csv=bench/results.csv")
bench:
	@if [ ! -f $(JAR) ]; then $(MAKE) build; fi
	java -cp $(JAR) personal.projects.sqlite.benchmark.BenchmarkRunner $(ARGS)

## clean: Remove build artifacts
clean:
	$(MVN) clean
	rm -rf target/

## help: Show this help message
help:
	@echo "Usage: make [target]"
	@echo ""
	@echo "Targets:"
	@grep -E '^##' Makefile | sed -e 's/## //g' -e 's/: /	- /'
