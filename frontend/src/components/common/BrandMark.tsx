import type { SVGProps } from "react";

import { cn } from "@/lib/utils";

export function BrandMark({ className, ...props }: SVGProps<SVGSVGElement>) {
  return (
    <svg
      viewBox="0 0 40 40"
      fill="none"
      aria-hidden="true"
      className={cn("h-9 w-9 shrink-0 text-brand-700", className)}
      {...props}
    >
      <path
        d="M20 11C15.5 7.5 10.5 7 5 9v22c5.5-2 10.5-1.5 15 2 4.5-3.5 9.5-4 15-2V9c-5.5-2-10.5-1.5-15 2Z"
        stroke="currentColor"
        strokeWidth="1.6"
        strokeLinejoin="round"
      />
      <path
        d="M20 11v22M10 14c2.2-.2 4.2.2 6 1.2M10 19c2.2-.2 4.2.2 6 1.2M24 15.2c1.8-1 3.8-1.4 6-1.2M24 20.2c1.8-1 3.8-1.4 6-1.2"
        stroke="currentColor"
        strokeWidth="1.4"
        strokeLinecap="round"
      />
      <path
        d="M20 2v3M11 3.5l1.5 2.6M29 3.5l-1.5 2.6"
        stroke="currentColor"
        strokeWidth="1.4"
        strokeLinecap="round"
      />
    </svg>
  );
}
