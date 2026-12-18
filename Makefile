# basex-tools: build, test and install locally.
PREFIX  ?= $(HOME)/.local
DATADIR ?= $(PREFIX)/share/basex-tools

.PHONY: all jar test install uninstall clean

all: jar

jar:
	mvn -q -DskipTests package

test:
	mvn -q verify

# jar → ~/.local/share/basex-tools/basex-tools.jar, launcher → ~/.local/bin/basex-tools
install: jar
	install -d $(DATADIR) $(PREFIX)/bin
	install -m 644 target/basex-tools-*-all.jar $(DATADIR)/basex-tools.jar
	install -m 755 bin/basex-tools $(PREFIX)/bin/basex-tools
	@echo "installed $(DATADIR)/basex-tools.jar and $(PREFIX)/bin/basex-tools"

uninstall:
	rm -rf $(DATADIR) $(PREFIX)/bin/basex-tools

clean:
	mvn -q clean
