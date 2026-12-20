<script lang="ts">
  import type { DirTree } from "@emf-vellum/client";
  import Self from "./DirTreeView.svelte";

  /** One node of the `dir` reference tree; a `truncated` node (a cycle / shared element) is marked, not expanded. */
  export let tree: DirTree;
</script>

<li>
  <span class="mono">{tree.id}</span>
  <span class="muted"> · {tree.type}{tree.truncated ? " ↩" : ""}</span>
  {#if tree.children.length > 0}
    <ul>
      {#each tree.children as child, i (`${child.id}-${i}`)}
        <Self tree={child} />
      {/each}
    </ul>
  {/if}
</li>
