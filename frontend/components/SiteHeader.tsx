import Link from "next/link";
import { SectionLink } from "./SectionLink";
import type { ReactNode } from "react";
import { ThemeToggle } from "./ThemeToggle";

type SiteHeaderProps =
  { page: "home" | "guide" } | { page: "app"; children: ReactNode; account: ReactNode };

const siteLinks = [
  { page: "home", href: "/", label: "Home" },
  { page: "guide", href: "/how-it-works", label: "How it works" },
];

export function SiteHeader(props: SiteHeaderProps) {
  const home = props.page === "home";

  return (
    <header
      lang="en"
      className={`sticky top-0 z-40 shrink-0 border-b ${
        home
          ? "-mb-16 border-white/10 bg-black/40 text-white backdrop-blur-md backdrop-brightness-90 sm:-mb-18"
          : "border-line/70 bg-canvas/90 text-ink backdrop-blur-2xl dark:border-white/[0.04]"
      }`}
    >
      <div className="mx-auto flex max-w-[87.5rem] flex-wrap items-center gap-x-1 px-2 min-[23rem]:gap-x-2 min-[23rem]:px-3 sm:gap-x-5 sm:px-6 lg:gap-x-10 lg:px-8">
        <Link
          href="/"
          prefetch={false}
          aria-label="HashTune home"
          className="flex h-16 shrink-0 items-center gap-1.5 font-bold tracking-tight sm:h-18 sm:text-[1.0625rem]"
        >
          {!home && <img src="/hashtune-logo-blue.svg" alt="" className="app-logo-light size-9" />}
          <img
            src="/hashtune-logo-white.svg"
            alt=""
            className={home ? "size-9" : "app-logo-dark size-9"}
          />
          <span className={home ? undefined : "hidden min-[30rem]:inline"}>HashTune</span>
        </Link>

        {props.page === "app" && props.children}

        <div className="ml-auto flex items-center gap-1 whitespace-nowrap min-[23rem]:gap-2 sm:gap-4 lg:gap-6">
          <nav
            aria-label="Main"
            className="flex items-center gap-3 text-[0.8125rem] font-semibold sm:gap-5 sm:text-sm lg:gap-7 [&>a]:py-3 [&>a]:underline-offset-[0.45rem] [&>a:hover]:underline [&>a[aria-current]]:underline"
          >
            {siteLinks.map((link) => (
              <Link
                key={link.href}
                href={link.href}
                prefetch={false}
                aria-current={props.page === link.page ? "page" : undefined}
                className={home && link.page === "home" ? "hidden min-[30rem]:block" : undefined}
              >
                {link.label}
              </Link>
            ))}
            {props.page !== "app" && (
              <>
                <SectionLink section="features" className="hidden sm:block">
                  Features
                </SectionLink>
                <SectionLink section="faq" className="hidden sm:block">
                  FAQ
                </SectionLink>
              </>
            )}
          </nav>
          {!home && <ThemeToggle className="focus-visible:ring-2 focus-visible:ring-brand" />}
          {props.page === "app" ? (
            props.account
          ) : (
            <Link
              href="/app"
              prefetch={false}
              className={`rounded-full px-3 py-2.5 text-[0.8125rem] font-bold transition-opacity hover:opacity-85 sm:px-5 sm:text-sm ${
                home ? "bg-white text-black shadow-lg max-sm:ml-2" : "bg-ink text-canvas"
              }`}
            >
              Open App
            </Link>
          )}
        </div>
      </div>
    </header>
  );
}
