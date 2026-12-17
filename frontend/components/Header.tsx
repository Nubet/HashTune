import { AuthControl } from "./AuthControl";
import { SiteHeader } from "./SiteHeader";

export type Page = "listen" | "library" | "history";

export function Header({ page, onPageChange }: { page: Page; onPageChange: (page: Page) => void }) {
  const links: { id: Page; label: string }[] = [
    { id: "listen", label: "Identify" },
    { id: "library", label: "Library" },
    { id: "history", label: "History" },
  ];

  return (
    <SiteHeader page="app" account={<AuthControl />}>
      <nav
        aria-label="App"
        className="order-last flex w-full justify-center gap-1 pb-3 sm:gap-2 min-[52rem]:order-none min-[52rem]:w-auto min-[52rem]:pb-0"
      >
        {links.map((link) => (
          <button
            key={link.id}
            type="button"
            aria-current={page === link.id ? "page" : undefined}
            onClick={() => onPageChange(link.id)}
            className={`rounded-full px-3.5 py-2 text-[0.8125rem] font-semibold transition-colors sm:text-sm ${
              page === link.id
                ? "bg-ink text-canvas shadow-[0_0.25rem_1rem_rgba(0,0,0,0.18)]"
                : "text-muted hover:bg-subtle hover:text-ink"
            }`}
          >
            {link.label}
          </button>
        ))}
      </nav>
    </SiteHeader>
  );
}
