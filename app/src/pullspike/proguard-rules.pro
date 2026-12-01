# B2-0 pull spike: McpServerController reaches PullSpikeResidency via
# reflection (Class.forName), so R8 must not strip or rename it. This file
# is only added to the release build when -PpullSpike=true.
-keep class ai.closepaw.spike.** { *; }
