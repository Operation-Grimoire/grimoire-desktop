/** Plural forms, keyed by `Intl.PluralRules` category; `other` is always present. */
export interface PluralMessage {
  zero?: string;
  one?: string;
  two?: string;
  few?: string;
  many?: string;
  other: string;
}

export type Message = string | PluralMessage;
export type Catalog = Readonly<Record<string, Message>>;

/** Named values for `{name}`, or a list for `%s` / `%1$s`. `count` also picks the plural form. */
export type MessageParams = Readonly<Record<string, string | number>> | readonly (string | number)[];

const pluralRulesCache = new Map<string, Intl.PluralRules>();

function pluralRules(lang: string): Intl.PluralRules {
  let rules = pluralRulesCache.get(lang);
  if (!rules) {
    try {
      rules = new Intl.PluralRules(lang);
    } catch {
      rules = new Intl.PluralRules("en");
    }
    pluralRulesCache.set(lang, rules);
  }
  return rules;
}

export function isPluralMessage(message: unknown): message is PluralMessage {
  return typeof message === "object" && message !== null && typeof (message as PluralMessage).other === "string";
}

/** The plural form for [count] in [lang], falling back to `other`. */
export function selectPlural(message: PluralMessage, count: number, lang: string): string {
  const category = pluralRules(lang).select(count) as keyof PluralMessage;
  // Many languages say "0 items" with their `other` form; an explicit zero form still wins.
  if (count === 0 && message.zero !== undefined) return message.zero;
  return message[category] ?? message.other;
}

function countOf(params: MessageParams | undefined): number | undefined {
  if (!params) return undefined;
  if (Array.isArray(params)) {
    const first = (params as readonly (string | number)[]).find((p) => typeof p === "number");
    return typeof first === "number" ? first : undefined;
  }
  const count = (params as Record<string, string | number>).count;
  return typeof count === "number" ? count : undefined;
}

/**
 * Fills `{name}` from named params, and `%s` / `%d` / `%1$s` from a list. Unknown names are left
 * as written so a missing value shows up rather than vanishing. `%%` is a literal percent sign.
 */
export function interpolate(text: string, params: MessageParams | undefined): string {
  if (!params) return text;
  if (Array.isArray(params)) {
    const list = params as readonly (string | number)[];
    let next = 0;
    return text.replace(/%(?:(\d+)\$)?([sd%])/g, (whole, position: string | undefined, kind: string) => {
      if (kind === "%") return "%";
      const index = position ? Number(position) - 1 : next++;
      return index < list.length ? String(list[index]) : whole;
    });
  }
  const named = params as Readonly<Record<string, string | number>>;
  return text.replace(/\{(\w+)\}/g, (whole, name: string) =>
    Object.prototype.hasOwnProperty.call(named, name) ? String(named[name]) : whole,
  );
}

/** A named `count` is a quantity, so it is shown with the language's digit grouping (1,234 / 1 234). */
function withGroupedCount(params: MessageParams | undefined, lang: string): MessageParams | undefined {
  if (!params || Array.isArray(params)) return params;
  const named = params as Readonly<Record<string, string | number>>;
  if (typeof named.count !== "number" || Math.abs(named.count) < 1000) return params;
  let grouped: string;
  try {
    grouped = named.count.toLocaleString(lang);
  } catch {
    grouped = String(named.count);
  }
  return { ...named, count: grouped };
}

/** Turns a catalog entry into display text for [lang]. */
export function formatMessage(message: Message, params: MessageParams | undefined, lang: string): string {
  const shown = withGroupedCount(params, lang);
  if (typeof message === "string") return interpolate(message, shown);
  const count = countOf(params) ?? 0;
  return interpolate(selectPlural(message, count, lang), shown);
}

/** Every `{name}` and `%1$s` placeholder in a message, sorted, for catalog integrity checks. */
export function placeholdersOf(message: Message): string[] {
  const texts = typeof message === "string" ? [message] : Object.values(message).filter((v): v is string => typeof v === "string");
  const found = new Set<string>();
  for (const text of texts) {
    for (const m of text.matchAll(/\{(\w+)\}|%(\d+\$)?[sd]/g)) found.add(m[1] ? `{${m[1]}}` : m[0]);
  }
  return [...found].sort();
}

/**
 * Looks [key] up in [catalog], then in [fallback] (English), and formats it. A key missing from
 * both comes back as itself, which a catalog test keeps from happening.
 */
export function translate(
  catalog: Catalog,
  fallback: Catalog,
  lang: string,
  key: string,
  params?: MessageParams,
): string {
  const own = Object.prototype.hasOwnProperty.call(catalog, key) ? catalog[key] : undefined;
  if (own !== undefined && (typeof own === "string" ? own.length > 0 : isPluralMessage(own))) {
    return formatMessage(own, params, lang);
  }
  const english = Object.prototype.hasOwnProperty.call(fallback, key) ? fallback[key] : undefined;
  return english === undefined ? key : formatMessage(english, params, "en");
}
