CXX ?= c++
PYTHON ?= python3
FLAGS = -std=c++20 -O3 -ffp-contract=off -Wall -Wextra -Wpedantic -Werror -Icore
SAN_FLAGS = -std=c++20 -O1 -g -ffp-contract=off -Wall -Wextra -Wpedantic -Werror -fsanitize=address,undefined -fno-omit-frame-pointer -Icore
HEADERS = core/fieldlab.hpp core/map.hpp
OPTICS_HEADERS = core/optics.hpp
.PHONY: all test test-all bench sanitize sanitize-all clean
all: build/replay build/check build/bench
build:
	mkdir -p build
build/replay: tools/replay.cpp $(HEADERS) | build
	$(CXX) $(FLAGS) $< -o $@
build/check: tests/check.cpp $(HEADERS) | build
	$(CXX) $(FLAGS) $< -o $@
build/bench: tools/bench.cpp $(HEADERS) | build
	$(CXX) $(FLAGS) $< -o $@
build/optics_check: tests/optics_check.cpp $(OPTICS_HEADERS) | build
	$(CXX) $(FLAGS) $< -o $@
build/zonemap_check: tests/zonemap_check.cpp core/map.hpp | build
	$(CXX) $(FLAGS) $< -o $@
build/check-san: tests/check.cpp $(HEADERS) | build
	$(CXX) $(SAN_FLAGS) $< -o $@
build/optics_check-san: tests/optics_check.cpp $(OPTICS_HEADERS) | build
	$(CXX) $(SAN_FLAGS) $< -o $@
build/zonemap_check-san: tests/zonemap_check.cpp core/map.hpp | build
	$(CXX) $(SAN_FLAGS) $< -o $@
test: build/check build/replay
	./build/check
	OPENBLAS_NUM_THREADS=1 $(PYTHON) tests/oracle.py build/replay
	$(PYTHON) tests/scenarios.py
test-all: test build/optics_check build/zonemap_check
	OPENBLAS_NUM_THREADS=1 $(PYTHON) tests/p04_boundary_check.py build/replay
	./build/optics_check
	./build/zonemap_check
	$(PYTHON) tools/survey_extended.py build/replay samples/synthetic-smooth.csv > /dev/null
	$(PYTHON) tools/survey_extended.py build/replay samples/synthetic-spike.csv > /dev/null
	@if [ -f tests/optics_reference.py ]; then OPENBLAS_NUM_THREADS=1 $(PYTHON) tests/optics_reference.py; else echo "skip: tests/optics_reference.py not present"; fi
bench: build/bench
	./build/bench
sanitize: build/check-san
	./build/check-san
sanitize-all: build/check-san build/optics_check-san build/zonemap_check-san
	ASAN_OPTIONS=detect_leaks=1 ./build/check-san
	ASAN_OPTIONS=detect_leaks=1 ./build/optics_check-san
	ASAN_OPTIONS=detect_leaks=1 ./build/zonemap_check-san
clean:
	rm -f build/check build/bench build/check-san build/replay build/optics_check build/zonemap_check build/optics_check-san build/zonemap_check-san
