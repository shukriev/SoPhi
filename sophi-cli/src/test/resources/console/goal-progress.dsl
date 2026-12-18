p:Plan|f: · 2 of 6   53s · qwen3-30b-a3b
t:  |p:▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰|f:▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱

t:  |ok:✓|t:  1  Read the release workflow                                                                           |f:0.4s
t:  |ok:✓|t:  2  Bump the japicmp baseline to 1.2.0                                                                   |f:12s
t:  |p:◉|t:  3  Run the SDK compatibility check                                                            |f:running · 41s
t:        ⠹ |tool:bash|t:  |m:mvn verify -B -pl sophi-sdk -am -DskipTests|t:   |f:12.3s
t:        |m:↑ Retrying with qwen3-30b-a3b: confidence 0.42 was below the threshold
t:  |f:○|t:  4  Push the tag v1.2.1
t:  |m:↻     Replanned after step 4: Central search lags behind downloads
t:  |f:○|t:  5  Poll repo1.maven.org for the 1.2.1 pom
t:  |f:○|t:  6  Report what was published

t:  |f:Esc stops the goal
