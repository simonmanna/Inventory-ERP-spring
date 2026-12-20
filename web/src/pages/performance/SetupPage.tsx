import { useSearchParams } from 'react-router';
import { Settings2 } from 'lucide-react';
import { ListPageHeader } from '@/components/list';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { tx } from '@/lib/i18n/tx';
import { ApprovalsTab } from './setup/ApprovalsTab';
import { BandsTab } from './setup/BandsTab';
import { KpisTab } from './setup/KpisTab';
import { PermissionsTab } from './setup/PermissionsTab';
import { ReasonsTab } from './setup/ReasonsTab';
import { SettingsTab } from './setup/SettingsTab';

/** What the company decides: the KPI library, who approves, who may do what, the rating bands, the reasons and the settings. */
export function SetupPage() {
  const [params, setParams] = useSearchParams();
  return (
    <div className="space-y-4">
      <ListPageHeader icon={Settings2} title={tx('Performance setup')} description={tx('KPIs, who approves, who may do what, rating bands, and the rules of the figures.')} />
      <Tabs value={params.get('tab') ?? 'kpis'} onValueChange={(tab) => setParams({ tab }, { replace: true })}>
        <TabsList className="h-auto flex-wrap">
          <TabsTrigger value="kpis">{tx('KPIs')}</TabsTrigger>
          <TabsTrigger value="approvals">{tx('Who approves')}</TabsTrigger>
          <TabsTrigger value="permissions">{tx('Permissions')}</TabsTrigger>
          <TabsTrigger value="bands">{tx('Rating bands')}</TabsTrigger>
          <TabsTrigger value="reasons">{tx('Reasons')}</TabsTrigger>
          <TabsTrigger value="settings">{tx('Settings')}</TabsTrigger>
        </TabsList>
        <TabsContent value="kpis"><KpisTab /></TabsContent>
        <TabsContent value="approvals"><ApprovalsTab /></TabsContent>
        <TabsContent value="permissions"><PermissionsTab /></TabsContent>
        <TabsContent value="bands"><BandsTab /></TabsContent>
        <TabsContent value="reasons"><ReasonsTab /></TabsContent>
        <TabsContent value="settings"><SettingsTab /></TabsContent>
      </Tabs>
    </div>
  );
}
