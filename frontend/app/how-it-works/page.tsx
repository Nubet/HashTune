import type { Metadata } from "next";
import { SiteHeader } from "@/components/SiteHeader";
import { Walkthrough } from "./Walkthrough";

export const metadata: Metadata = {
  title: "How it works | HashTune",
  description: "Follow a five-second clip through HashTune, from sound waves to a matching song.",
};

export default function HowItWorksPage() {
  return (
    <>
      <SiteHeader page="guide" />
      <Walkthrough />
    </>
  );
}
