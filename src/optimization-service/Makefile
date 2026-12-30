.PHONY: native
native: src/_fast.so

src/_fast.so: src/_fast_xes.c src/_fast_graph.c
	$(CC) -O3 -Wall -Wextra -shared -fPIC $^ -lexpat -o $@.tmp
	mv $@.tmp $@

.PHONY: test
test: native
	PYTHONPATH=src python3 -c 'import _native; assert _native.lib'
	python3 tests/run_tests.py
