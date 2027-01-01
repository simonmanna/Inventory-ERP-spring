/** Developer Settings: the side menu as a tree of boxes. A band or module stands for everything below it. */
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Blocks, ChevronDown } from 'lucide-react';
import { menuBands } from '@/components/layout/app-shell';
import { Badge } from '@/components/ui/badge';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import { useLicense } from '@/features/license/api';
import { usePosSettings, type PosNavVisibility } from '@/features/pos/api';
import { MODULE_FEATURES, featureEnabled, featureLicensed } from '@/lib/features';
import { tx } from '@/lib/i18n/tx';
import { pageShown, shownState, showPages, type MenuPage, type Switches } from '@/lib/menu-visibility';
import { useModuleCatalog } from '@/lib/use-module-catalog';
import { cn } from '@/lib/utils';

/** Modules without an entry of their own: parts of AI Operations Intelligence. */
const PARTS = MODULE_FEATURES.filter((f) => f.sections.length === 0);

function Box({ state, disabled, onChange, children }: {
  state: 'all' | 'some' | 'none'; disabled?: boolean; onChange: (on: boolean) => void; children: ReactNode;
}) {
  return (
    <label className={cn('flex min-w-0 flex-1 items-center gap-2 py-1', disabled ? 'cursor-not-allowed opacity-60' : 'cursor-pointer')}>
      <input type="checkbox" className="h-4 w-4 shrink-0 rounded" checked={state === 'all'} disabled={disabled}
        ref={(el) => { if (el) el.indeterminate = state === 'some'; }}
        // From "some" the first press shows all of them.
        onChange={() => onChange(state !== 'all')} />
      <span className="flex min-w-0 flex-wrap items-center gap-x-2">{children}</span>
    </label>
  );
}

function OpenButton({ open, label, onClick }: { open: boolean; label: string; onClick: () => void }) {
  return (
    <button type="button" className="rounded p-1 hover:bg-muted" aria-expanded={open} aria-label={label} onClick={onClick}>
      <ChevronDown className={cn('h-4 w-4 transition-transform', !open && '-rotate-90 rtl:rotate-90')} />
    </button>
  );
}

export function SidebarMenuCard({ features, onChange, posPages, onPosPages, action }: {
  features: Switches; onChange: (next: Switches) => void;
  /** Changes, not saved yet, to the pages that have a switch in the POS settings. */
  posPages: PosNavVisibility; onPosPages: (next: PosNavVisibility) => void;
  action?: ReactNode;
}) {
  const { t } = useTranslation();
  const { data: license } = useLicense();
  const { data: pos } = usePosSettings();
  const { data: catalog } = useModuleCatalog();
  const [open, setOpen] = useState<Record<string, boolean>>({});
  const toggleOpen = (key: string) => setOpen((o) => ({ ...o, [key]: !o[key] }));

  const bands = useMemo(() => menuBands(t, license?.features, pos?.posMode, catalog), [t, license?.features, pos?.posMode, catalog]);
  const all = useMemo(() => bands.flatMap((b) => b.modules.flatMap((m) => m.pages)), [bands]);
  /** The switches with those of the POS settings written as the others are. */
  const view = useMemo(() => {
    const out = { ...features };
    for (const p of all) if (p.posSwitch && (posPages[p.posSwitch] ?? pos?.[p.posSwitch]) === false) out[p.key] = false;
    return out;
  }, [features, all, posPages, pos]);

  const show = (pages: MenuPage[], on: boolean) => {
    const next = showPages(view, all, pages, on);
    const own = { ...posPages };
    for (const p of all) {
      if (!p.posSwitch) continue;
      if (p.switches.every((s) => next[s] !== false)) own[p.posSwitch] = next[p.key] !== false;
      delete next[p.key];
    }
    onPosPages(own);
    onChange(next);
  };

  const count = (pages: MenuPage[]) => {
    const s = shownState(view, pages);
    return <span className="text-xs font-normal text-muted-foreground">{tx('{{on}} of {{of}} shown', { on: s.on, of: s.of })}</span>;
  };
  const notInPlan = <Badge variant="outline" className="text-[10px]">{tx('not in your plan')}</Badge>;

  const page = (p: MenuPage) => (
    <li key={p.key} className="flex">
      <Box state={pageShown(view, p) ? 'all' : 'none'} disabled={p.locked || !p.licensed} onChange={(on) => show([p], on)}>
        <span className="text-sm">{p.label}</span>
        {p.locked ? <span className="text-xs text-muted-foreground">{tx('Always shown, so that you can change this list.')}</span> : null}
        {!p.licensed ? notInPlan : null}
      </Box>
    </li>
  );

  return (
    <Card data-testid="sidebar-menu">
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-2">
          <div className="flex items-center gap-2">
            <Blocks className="h-4 w-4 text-muted-foreground" />
            <div>
              <CardTitle>{tx('Sidebar menu')}</CardTitle>
              <CardDescription>
                {tx('Tick what the sidebar shows, for everyone in the company. Taking out a heading or a module takes out everything below it. A page that is left out still opens by its address.')}
              </CardDescription>
            </div>
          </div>
          {action}
        </div>
      </CardHeader>
      <CardContent className="space-y-2">
        {bands.map((b) => {
          const pages = b.modules.flatMap((m) => m.pages);
          const bandOpen = open[`band:${b.key}`] !== false;
          return (
            <section key={b.key} className="rounded-lg border">
              <div className="flex items-center gap-1 rounded-t-lg bg-muted/40 px-2 py-1">
                <OpenButton open={bandOpen} label={b.label} onClick={() => setOpen((o) => ({ ...o, [`band:${b.key}`]: !bandOpen }))} />
                <Box state={shownState(view, pages).state} disabled={shownState(view, pages).of === 0} onChange={(on) => show(pages, on)}>
                  <span className="text-sm font-semibold">{b.label}</span>{count(pages)}
                </Box>
              </div>
              {bandOpen ? (
                <ul className="px-2 py-1 ps-8">
                  {b.modules.map((m) => (m.label ? (
                    <li key={m.key}>
                      <div className="flex items-center gap-1">
                        <OpenButton open={!!open[m.key]} label={m.label} onClick={() => toggleOpen(m.key)} />
                        <Box state={shownState(view, m.pages).state} disabled={shownState(view, m.pages).of === 0} onChange={(on) => show(m.pages, on)}>
                          <span className="text-sm font-medium">{m.label}</span>
                          {shownState(view, m.pages).of > 0 ? count(m.pages) : notInPlan}
                        </Box>
                      </div>
                      {open[m.key] ? <ul className="mb-1 ms-3 border-s ps-6">{m.pages.map(page)}</ul> : null}
                    </li>
                  ) : m.pages.map(page)))}
                </ul>
              ) : null}
            </section>
          );
        })}
        <section className="rounded-lg border px-3 py-2">
          <div className="text-sm font-semibold">{tx('Parts of AI Operations Intelligence')}</div>
          {PARTS.map((f) => {
            const licensed = featureLicensed(license?.features, f.key);
            return (
              <Box key={f.key} state={licensed && featureEnabled(features, f.key) ? 'all' : 'none'} disabled={!licensed}
                onChange={(on) => onChange({ ...features, [f.key]: on })}>
                <span className="text-sm">{f.label}</span>
                {!licensed ? notInPlan : null}
                <span className="basis-full text-xs text-muted-foreground">{f.description}</span>
              </Box>
            );
          })}
        </section>
      </CardContent>
    </Card>
  );
}
