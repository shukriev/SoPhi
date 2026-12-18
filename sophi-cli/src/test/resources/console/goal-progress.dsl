p:Plan|f: · 2 of 6   44s · qwen3-30b-a3b
t:  |p:▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰▰|f:▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱▱

t:  |ok:✓|t:  1  Read the release workflow                                                                           |f:2.4s
t:  |ok:✓|t:  2  Check the version in pom.xml                                                                        |f:0.6s
t:  |p:◉|t:  3  Build and verify the SDK module                                                            |f:running · 41s
t:        ⠹ |tool:bash|t:  |m:mvn verify -B -pl sophi-sdk -am -DskipTests|t:   |f:12.3s
t:        |m:↑ Retrying with qwen3-235b-a22b: confidence 0.42 was below the threshold
t:  |f:○|t:  4  Tag the release
t:  |m:↻     Replanned after step 4: no tag permission
t:  |f:○|t:  5  Publish to Maven Central
t:  |f:○|t:  6  Report what was published

t:  |f:Esc stops the goal
