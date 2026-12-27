CXX ?= c++
FLAGS = -std=c++20 -O3 -ffp-contract=off -Wall -Wextra -Wpedantic -Werror -Icore
HEADERS = core/fieldlab.hpp core/map.hpp
.PHONY: all test bench sanitize clean
all: build/replay build/check build/bench
build:
	mkdir -p build
build/replay: tools/replay.cpp $(HEADERS) | build
	$(CXX) $(FLAGS) $< -o $@
build/check: tests/check.cpp $(HEADERS) | build
	$(CXX) $(FLAGS) $< -o $@
build/bench: tools/bench.cpp $(HEADERS) | build
	$(CXX) $(FLAGS) $< -o $@
test: build/check build/replay
	./build/check
	OPENBLAS_NUM_THREADS=1 python3 tests/oracle.py build/replay
	python3 tests/scenarios.py
bench: build/bench
	./build/bench
sanitize: | build
	$(CXX) $(FLAGS) -O1 -g -fsanitize=address,undefined -fno-omit-frame-pointer tests/check.cpp -o build/check-san
	./build/check-san
clean:
	rm -f build/check build/bench build/check-san build/replay
