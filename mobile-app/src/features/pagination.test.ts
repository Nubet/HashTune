import * as React from "react";
import type { ReactElement, ReactNode } from "react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { HistoryItem } from "@/lib/api/contracts";
import HistoryScreen from "./history/history-screen";
import LibraryScreen from "./library/library-screen";

const mocks = vi.hoisted(() => ({
  history: { data: undefined as { pages: HistoryItem[][] } | undefined },
  library: {
    hasNextPage: true,
    isFetchNextPageError: false,
    isFetchingNextPage: false,
    error: null as Error | null,
    fetchNextPage: vi.fn(async () => {}),
    refetch: vi.fn(async () => {}),
  },
}));

vi.mock("react", async (importOriginal) => ({
  ...(await importOriginal<typeof React>()),
  useMemo: (calculate: () => unknown) => calculate(),
  useCallback: (callback: unknown) => callback,
  useState: (initial: unknown) => [initial, vi.fn()],
}));
vi.mock("react-native", () => ({
  FlatList: "FlatList",
  View: "View",
  Text: "Text",
  TextInput: "TextInput",
  ActivityIndicator: "ActivityIndicator",
  Alert: { alert: vi.fn() },
}));
vi.mock("@/components/ui", () => ({
  Button: "Button",
  Heading: "Heading",
  Message: "Message",
}));
vi.mock("@/components/session-status", () => ({
  SessionStatus: "SessionStatus",
}));
vi.mock("@/components/choice-chip", () => ({ ChoiceChip: "ChoiceChip" }));
vi.mock("@/theme/theme", () => ({ useTheme: () => ({}), fonts: {} }));
vi.mock("./history/history-entry", () => ({ HistoryEntry: "HistoryEntry" }));
vi.mock("./library/library-entry", () => ({
  LibraryEntryRow: "LibraryEntryRow",
}));
vi.mock("./history/use-history", () => ({
  useHistory: () => ({ session: {}, history: mocks.history, clear: {} }),
}));
vi.mock("./library/use-library", () => ({
  useLibrary: () => mocks.library,
  libraryEntryKey: vi.fn(),
}));

type ControlProps = {
  label?: string;
  description?: string;
  onPress?: () => void;
  children?: ReactNode;
};
type ListProps = {
  data: HistoryItem[];
  ListFooterComponent: ReactElement<ControlProps> | null;
};

beforeEach(() => {
  vi.clearAllMocks();
  mocks.history.data = undefined;
  mocks.library.hasNextPage = true;
  mocks.library.isFetchNextPageError = false;
  mocks.library.error = null;
});

describe("paginated screens", () => {
  it("keeps the first history entry for each ID in its original order", () => {
    const first: HistoryItem = {
      id: "first",
      status: "NO_MATCH",
      source: "MICROPHONE",
      createdAt: "2026-10-11",
    };
    const second = { ...first, id: "second" };
    const third = { ...first, id: "third" };
    mocks.history.data = {
      pages: [
        [first, { ...first, confidence: 0.5 }, second],
        [{ ...first, confidence: 0.9 }, second, third],
      ],
    };
    const list = HistoryScreen() as ReactElement<ListProps>;
    expect(list.props.data).toEqual([first, second, third]);
    expect(list.props.data[0]).toBe(first);
    expect(mocks.history.data.pages.map((page) => page.length)).toEqual([3, 3]);
  });

  it("shows an empty history before pages are loaded", () => {
    expect((HistoryScreen() as ReactElement<ListProps>).props.data).toEqual([]);
  });

  it("shows next-page errors in the footer and retries only the next page", () => {
    mocks.library.isFetchNextPageError = true;
    mocks.library.error = new Error("Connection lost");
    const list = LibraryScreen() as ReactElement<ListProps>;
    const children = React.Children.toArray(
      list.props.ListFooterComponent?.props.children,
    ) as ReactElement<ControlProps>[];
    expect(children[0]?.props.description).toBe("Connection lost");
    expect(children[1]?.props.label).toBe("Try again");
    children[1]?.props.onPress?.();
    expect(mocks.library.fetchNextPage).toHaveBeenCalledOnce();
    expect(mocks.library.refetch).not.toHaveBeenCalled();
  });

  it("retains Load more for normal pagination", () => {
    const list = LibraryScreen() as ReactElement<ListProps>;
    expect(list.props.ListFooterComponent?.props.label).toBe("Load more");
    list.props.ListFooterComponent?.props.onPress?.();
    expect(mocks.library.fetchNextPage).toHaveBeenCalledOnce();
  });

  it("hides pagination after the last page", () => {
    mocks.library.hasNextPage = false;
    expect(
      (LibraryScreen() as ReactElement<ListProps>).props.ListFooterComponent,
    ).toBeNull();
  });
});
