.PHONY: install uninstall test check
INSTALL_BIN ?= $(HOME)/bin/repl-mcp

# Install a small wrapper that execs this checkout's launcher, so updates
# arrive with `git pull`. The launcher locates server.clj relative to itself.
install:
	mkdir -p "$(dir $(INSTALL_BIN))"
	printf '#!/bin/sh\nexec "%s/repl-mcp" "$$@"\n' "$(CURDIR)" > "$(INSTALL_BIN).tmp"
	chmod 755 "$(INSTALL_BIN).tmp"
	mv "$(INSTALL_BIN).tmp" "$(INSTALL_BIN)"
	@echo "Installed $(INSTALL_BIN) -> $(CURDIR)/repl-mcp"

uninstall:
	rm -f "$(INSTALL_BIN)"

test:
	bb test

check: test
