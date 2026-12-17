"use client";

import Link from "next/link";
import type { ReactNode } from "react";

type SectionLinkProps = {
  section: "features" | "faq";
  className: string;
  children: ReactNode;
};

export function SectionLink({ section, className, children }: SectionLinkProps) {
  const hash = `#${section}`;

  return (
    <Link
      href={`/${hash}`}
      prefetch={false}
      className={className}
      onNavigate={(event) => {
        if (
          window.location.pathname !== "/" ||
          matchMedia("(prefers-reduced-motion: reduce)").matches
        )
          return;
        const target = document.getElementById(section);
        if (!target) return;

        event.preventDefault();
        if (window.location.hash !== hash) window.history.pushState(null, "", hash);
        target.scrollIntoView({ behavior: "smooth" });
      }}
    >
      {children}
    </Link>
  );
}
