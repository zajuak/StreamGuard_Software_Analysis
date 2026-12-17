SOURCES := $(wildcard src/streamguard/*.java)
JAR := build/streamguard.jar

.PHONY: all demo test report oracle jdk oss
all: $(JAR)

$(JAR): $(SOURCES) Makefile resources/report.html
	mkdir -p build
	@set -eu; classes=$$(mktemp -d build/classes.XXXXXX); \
	trap 'find "$$classes" -depth -delete' EXIT; \
	javac --release 17 -encoding UTF-8 -Xlint:all -Werror -d "$$classes" $(SOURCES); \
	jar --create --file $@ --main-class streamguard.Main -C "$$classes" . -C resources report.html

demo: $(JAR)
	java -jar $(JAR) examples

test: $(JAR)
	mkdir -p build/test-classes
	javac --release 17 -encoding UTF-8 -d build/test-classes examples/*.java tests/*.java tests/external/*.java tests/advanced/*.java
	java -cp build/test-classes RuntimeCheck
	python3 tests/check.py
	python3 tests/verify.py

report: $(JAR)
	java -jar $(JAR) --html build/report.html examples tests/external

oracle: $(JAR)
	python3 tests/oracle.py

jdk: $(JAR)
	python3 tests/jdk.py

oss: $(JAR)
	python3 experiments/compare.py
