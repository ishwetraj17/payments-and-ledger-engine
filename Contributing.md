# Contributing to Payments & Ledger Engine

Thanks for your interest in contributing.

## Ways to Contribute
- Report bugs via GitHub Issues
- Suggest improvements to architecture or documentation
- Submit pull requests for bug fixes or enhancements

## Before Submitting a PR
- Make sure all existing tests pass: `mvn test` (Docker is required for Testcontainers-backed tests)
- Add tests for any new behaviour
- Follow the existing code style and package structure
- Reference the relevant architecture doc in your PR description

## Running Tests
```bash
# Unit tests
mvn test

# Integration tests (requires Docker)
mvn test -Dtest="*IT"

# Concurrency tests
mvn test -Dtest="*ConcurrencyIT"
```

## Questions
Open a GitHub Discussion or raise an Issue — happy to help.
```

- Scroll down → **Commit changes** → **Commit changes**

---
