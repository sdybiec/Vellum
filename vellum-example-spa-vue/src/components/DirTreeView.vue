<script setup lang="ts">
import type { DirTree } from "@emf-vellum/client";

/** One node of the `dir` reference tree; a `truncated` node (a cycle / shared element) is marked, not expanded. */
defineProps<{ tree: DirTree }>();
</script>

<template>
  <li>
    <span class="mono">{{ tree.id }}</span>
    <span class="muted"> · {{ tree.type }}{{ tree.truncated ? " ↩" : "" }}</span>
    <ul v-if="tree.children.length > 0">
      <DirTreeView v-for="(child, i) in tree.children" :key="`${child.id}-${i}`" :tree="child" />
    </ul>
  </li>
</template>

<script lang="ts">
// A named component so the template above can recurse into itself.
export default { name: "DirTreeView" };
</script>
