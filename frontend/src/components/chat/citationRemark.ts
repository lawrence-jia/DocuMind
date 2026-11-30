interface MarkdownNode {
  type: string;
  value?: string;
  url?: string;
  children?: MarkdownNode[];
}

export function citationRemark(validIndexes: ReadonlySet<number>, hrefPrefix: string) {
  return () => (tree: MarkdownNode) => {
    const visit = (node: MarkdownNode) => {
      if (!node.children || ["link", "linkReference", "code", "inlineCode", "html"].includes(node.type)) return;
      node.children = node.children.flatMap((child) => {
        if (child.type !== "text" || !child.value) {
          visit(child);
          return [child];
        }
        const result: MarkdownNode[] = [];
        const pattern = /\[来源(\d+)\]/g;
        let position = 0;
        let match: RegExpExecArray | null;
        while ((match = pattern.exec(child.value)) !== null) {
          const index = Number(match[1]);
          if (!Number.isSafeInteger(index) || !validIndexes.has(index)) continue;
          if (match.index > position) result.push({ type: "text", value: child.value.slice(position, match.index) });
          result.push({ type: "link", url: `${hrefPrefix}${index}`, children: [{ type: "text", value: String(index) }] });
          position = match.index + match[0].length;
        }
        if (position === 0) return [child];
        if (position < child.value.length) result.push({ type: "text", value: child.value.slice(position) });
        return result;
      });
    };
    visit(tree);
  };
}
