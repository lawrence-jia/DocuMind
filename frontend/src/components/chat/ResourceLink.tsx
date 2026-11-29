import { useState, type ReactNode } from "react";
import { downloadResource } from "@/lib/resource";
import { toast } from "sonner";

export function ResourceLink({
  reference,
  name,
  children
}: {
  reference: string;
  name?: string;
  children: ReactNode;
}) {
  const [loading, setLoading] = useState(false);
  return (
    <button
      type="button"
      disabled={loading}
      className="text-[var(--accent-primary)] underline-offset-4 hover:underline disabled:opacity-50"
      onClick={async () => {
        setLoading(true);
        try {
          await downloadResource(reference, name || "附件");
        } catch {
          toast.error("附件不存在、已过期或无权访问");
        } finally {
          setLoading(false);
        }
      }}
    >
      {loading ? "正在读取…" : children}
    </button>
  );
}
