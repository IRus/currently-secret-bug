#!/bin/sh
# Run after the queue matrix, without concurrent CPU benchmarks.
set -eu
mkdir -p build/battle
opts="-p implementation=MY,GRAPH,LAZY,VERTEX,HYBRID,STRIPED,LINKED,SEGMENT -prof gc -foe true -f 2 -wi 2 -i 4 -w 500ms -r 500ms -rf json"
measure() {
    name="$1"
    shift
    sh gradlew --no-daemon --no-watch-fs -Pkotlin.compiler.execution.strategy=in-process --console=plain jmh \
        --args="$* $opts -rff build/battle/$name.json"
}
for threads in 1 4 8; do
    measure "registration-$threads" 'bench.RegistrationBenchmark.(compatible|conflict)$' -t "$threads"
done
measure try-owners bench.RegistrationBenchmark.compatible -t 8 -p tryOwners=true
measure parallel 'bench.RegistrationBenchmark.(independent|rejected|rotating)$' -t 8 -p tryOwners=true
measure operations 'bench.MutexBenchmark.(backlog|fanOut|uncontended|afterPeak|rejected|shared|distinct|masks)$' -t 1
