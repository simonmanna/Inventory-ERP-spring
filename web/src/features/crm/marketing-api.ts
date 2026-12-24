import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import type { Tone } from '@/components/list';

/** Marketing in CRM (ADR-S109): campaigns, audiences, messages, follow-ups, accounts and opt-outs. */

const BASE = '/crm/marketing';

export type Channel = 'email' | 'sms' | 'whatsapp';
export const CHANNELS: Channel[] = ['email', 'sms', 'whatsapp'];
export const CHANNEL_LABEL: Record<Channel, string> = { email: tx('Email'), sms: tx('SMS'), whatsapp: tx('WhatsApp') };

// ---- Campaigns ----

export type CampaignStatus = 'draft' | 'active' | 'paused' | 'done' | 'cancelled';
export type CampaignType = 'email' | 'sms' | 'whatsapp' | 'social' | 'event' | 'print' | 'broadcast' | 'referral' | 'other';

export const CAMPAIGN_TYPE_LABEL: Record<CampaignType, string> = {
  email: tx('Email'), sms: tx('SMS'), whatsapp: tx('WhatsApp'), social: tx('Social media'), event: tx('Fair or event'),
  print: tx('Print'), broadcast: tx('Radio and TV'), referral: tx('Referral'), other: tx('Other'),
};
export const CAMPAIGN_STATUS_LABEL: Record<CampaignStatus, string> = {
  draft: tx('Planned'), active: tx('Running'), paused: tx('Paused'), done: tx('Finished'), cancelled: tx('Cancelled'),
};
export const CAMPAIGN_STATUS_TONE: Record<CampaignStatus, Tone> = {
  draft: 'neutral', active: 'success', paused: 'warning', done: 'info', cancelled: 'danger',
};

export interface Campaign {
  id: string;
  code: string;
  name: string;
  type: CampaignType;
  goal: string | null;
  status: CampaignStatus;
  startDate: string | null;
  endDate: string | null;
  budget: number;
  expectedLeads: number | null;
  expectedSales: number | null;
  ownerId: string | null;
  ownerName: string | null;
  cost: number;
  leads: number;
  opportunities: number;
  /** Of those, the ones that are neither won nor lost. */
  openCount: number;
  won: number;
  wonValue: number;
  openValue: number;
  sent: number;
  clicked: number;
  costPerLead: number | null;
  costPerWon: number | null;
  salesPerCost: number | null;
}

export interface CampaignCost { id: string; date: string; description: string; amount: number; expenseId: string | null }

export interface CampaignDetail extends Campaign {
  costs: CampaignCost[];
  bySource: Array<{ name: string | null; leads: number; won: number }>;
  months: Array<{ month: string; cost: number; leads: number; won: number }>;
  heldMessages?: number;
  stoppedFollowUps?: number;
}

export interface Results {
  cost: number;
  leads: number;
  won: number;
  wonValue: number;
  sent: number;
  clicked: number;
  optedOut: number;
  costPerLead: number | null;
  costPerWon: number | null;
  salesPerCost: number | null;
}

export interface MarketingDashboard {
  from: string;
  to: string;
  now: Results;
  before: Results;
  months: Array<{ month: string; cost: number; leads: number; won: number }>;
  campaigns: Campaign[];
  channels: Array<{ channel: Channel; sent: number; delivered: number; failed: number; clicked: number; optedOut: number }>;
  running: number;
  upcoming: Array<{ id: string; name: string; channel: Channel; scheduledAt: string; confirmedRecipients: number | null }>;
  attention: Array<{ kind: 'message' | 'followUp' | 'account' | 'budget' | 'ended'; id: string; name: string; reason: string | null; at: string | null }>;
}

// ---- Audiences ----

export type AudienceKind = 'customers' | 'leads';
export type Rules = Record<string, string[] | number | boolean>;

export interface Audience {
  id: string;
  name: string;
  description: string | null;
  kind: AudienceKind;
  rules: Rules;
  updatedAt: string;
  /** Names of the products and people the rules point to, on a single audience only. */
  names?: Record<string, string>;
}

export type ReachReason = 'reachable' | 'no_address' | 'opted_out' | 'no_consent' | 'duplicate';
export type Reach = Record<ReachReason, number>;

export interface Person {
  partnerId: string | null;
  dealId: string | null;
  name: string;
  email: string | null;
  phone: string | null;
}

export interface AudiencePreview { total: number; reach: Record<Channel, Reach>; sample: Person[] }

export interface AudienceLookups {
  /** With the number of customers each of them has. */
  customerTypes: Array<{ id: string; n: number }>;
  districts: Array<{ id: string; n: number }>;
  levels: Array<{ id: string; n: number }>;
  categories: Array<{ id: string; name: string }>;
  branches: Array<{ id: string; name: string }>;
  productCategories: Array<{ id: string; name: string }>;
}

// ---- Messages and follow-ups ----

export interface TemplateValue { name: string; value: string }

/** What a message or a follow-up says; which fields count depends on the channel. */
export interface MessageContent {
  channel: Channel;
  subject: string | null;
  body: string | null;
  linkUrl: string | null;
  linkLabel: string | null;
  templateName: string | null;
  templateLanguage: string | null;
  templateParams: TemplateValue[] | null;
}

export interface Counts {
  waiting: number;
  sent: number;
  delivered: number;
  failed: number;
  unknown: number;
  skipped: number;
  clicked: number;
  optedOut: number;
  smsCost: number | null;
  smsCostCurrency: string | null;
}

export type MessageStatus = 'draft' | 'scheduled' | 'sending' | 'paused' | 'sent' | 'cancelled';

export interface MarketingMessage extends MessageContent, Counts {
  id: string;
  name: string;
  campaignId: string | null;
  campaignName: string | null;
  audienceId: string | null;
  audienceName: string | null;
  audienceKind: AudienceKind | null;
  status: MessageStatus;
  scheduledAt: string | null;
  confirmedRecipients: number | null;
  startedAt: string | null;
  finishedAt: string | null;
  pausedReason: string | null;
  createdAt: string;
  updatedAt: string;
  /** Customers who bought something in the two weeks after they got it. */
  bought?: number | null;
  reasons?: Array<{ status: DeliveryStatus; reason: string | null; n: number }>;
}

export const MESSAGE_STATUS_LABEL: Record<MessageStatus, string> = {
  draft: tx('Draft'), scheduled: tx('Planned'), sending: tx('Sending'), paused: tx('On hold'), sent: tx('Sent'), cancelled: tx('Cancelled'),
};
export const MESSAGE_STATUS_TONE: Record<MessageStatus, Tone> = {
  draft: 'neutral', scheduled: 'info', sending: 'accent', paused: 'warning', sent: 'success', cancelled: 'neutral',
};

export type DeliveryStatus = 'queued' | 'sending' | 'sent' | 'delivered' | 'failed' | 'skipped' | 'unknown' | 'cancelled';
export const DELIVERY_STATUS_LABEL: Record<DeliveryStatus, string> = {
  queued: tx('Waiting'), sending: tx('Sending'), sent: tx('Sent'), delivered: tx('Delivered'), failed: tx('Not delivered'),
  skipped: tx('Left out'), unknown: tx('Not certain'), cancelled: tx('Cancelled'),
};
export const DELIVERY_STATUS_TONE: Record<DeliveryStatus, Tone> = {
  queued: 'neutral', sending: 'accent', sent: 'success', delivered: 'success', failed: 'danger', skipped: 'warning', unknown: 'warning',
  cancelled: 'neutral',
};

/** Why somebody got nothing: a code, a sentence of the server, or the provider's own words, which are shown as they came. */
const REASON_LABEL: Record<string, string> = {
  no_address: tx('No address for this channel'), duplicate: tx('Same address as somebody else in the list'), opted_out: tx('Opted out'),
  no_consent: tx('Has not agreed to messages'), too_late: tx('Too late to send'), no_longer_due: tx('No longer applies'),
  'The phone was off or out of reach': tx('The phone was off or out of reach'),
  'This number does not exist': tx('This number does not exist'),
  'This number is not in use': tx('This number is not in use'),
  'Not a number that takes SMS': tx('Not a number that takes SMS'),
  'The network did not deliver it': tx('The network did not deliver it'),
  "Is on the network's do-not-disturb list": tx("Is on the network's do-not-disturb list"),
  'Asked the network to stop these messages': tx('Asked the network to stop these messages'),
  'Replied STOP to an earlier message': tx('Replied STOP to an earlier message'),
  'Stopped marketing messages in WhatsApp': tx('Stopped marketing messages in WhatsApp'),
  "The Africa's Talking account has no credit left": tx("The Africa's Talking account has no credit left"),
  'Twilio does not accept the account SID and the token': tx('Twilio does not accept the account SID and the token'),
  'The campaign is paused': tx('The campaign is paused'), 'The campaign is over': tx('The campaign is over'),
  'The campaign is cancelled': tx('The campaign is cancelled'), 'The campaign is a draft again': tx('The campaign is a draft again'),
  'The planned time passed while the system was not running': tx('The planned time passed while the system was not running'),
  'There is no account for this channel; set one up in the marketing settings': tx('There is no account for this channel; set one up in the marketing settings'),
};
/** The sentences with numbers in them. */
const REASON_WITH: Array<[RegExp, (m: RegExpMatchArray) => string]> = [
  [/^The audience has grown from (\d+) to (\d+) people$/, (m) => tx('The audience has grown from {{from}} to {{to}} people', { from: m[1], to: m[2] })],
  [/^(\d+) people were due today, more than the (\d+) allowed; nobody of them was written to$/,
    (m) => tx('{{n}} people were due today, more than the {{max}} allowed; nobody of them was written to', { n: m[1], max: m[2] })],
  [/^The last (\d+) people could not be reached: ([^]+)$/, (m) => tx('The last {{n}} people could not be reached: {{reason}}', { n: m[1], reason: reasonLabel(m[2]) })],
];
export function reasonLabel(reason: string | null | undefined): string {
  if (!reason) return '';
  if (REASON_LABEL[reason]) return REASON_LABEL[reason];
  for (const [form, say] of REASON_WITH) {
    const m = reason.match(form);
    if (m) return say(m);
  }
  return reason;
}

export interface Recipient {
  id: string;
  partnerId: string | null;
  dealId: string | null;
  name: string | null;
  address: string | null;
  status: DeliveryStatus;
  reason: string | null;
  sentAt: string | null;
  clicks: number;
  optedOutAt: string | null;
  sentText: string | null;
}

/** The message as the first person of the list would get it. */
export interface Sample { name: string | null; subject: string | null; text: string | null; html: string | null }

export interface MessageCheck {
  problems: string[];
  notes: string[];
  recipients: number;
  total: number;
  breakdown: Reach;
  sample: Sample;
  smsParts: number | null;
  smsTotal: number | null;
  dailyLimit: number;
  leftToday: number;
  days: number;
  quietFrom: string;
  quietTo: string;
}

export type Trigger = 'new_customer' | 'no_purchase' | 'open_quotation';
export const TRIGGER_LABEL: Record<Trigger, string> = {
  new_customer: tx('A new customer is added'), no_purchase: tx('A customer has stopped buying'), open_quotation: tx('A quotation stays open'),
};

export interface FollowUp extends MessageContent, Counts {
  id: string;
  name: string;
  trigger: Trigger;
  days: number;
  audienceId: string | null;
  audienceName: string | null;
  campaignId: string | null;
  campaignName: string | null;
  maxPerDay: number;
  isActive: boolean;
  activeSince: string | null;
  pausedReason: string | null;
  lastRunAt: string | null;
}

export interface FollowUpPreview {
  problems: string[];
  days: number;
  total: number;
  breakdown: Reach;
  sample: Sample;
}

/** What stands in the way of sending; the server answers with these codes. */
export const PROBLEM_LABEL: Record<string, string> = {
  no_audience: tx('Choose who gets the message.'),
  no_template: tx('Choose an approved WhatsApp template.'),
  no_values: tx('Fill in every value of the template.'),
  no_subject: tx('Write a subject.'),
  no_text: tx('Write the message.'),
  no_link: tx('The text uses {{link}}, but there is no link.', { link: '{{link}}' }),
  no_public_url: tx('Enter the address of this system in the marketing settings. Links and opt-outs need it.'),
  no_account: tx('This channel has no account yet. Connect one in the marketing settings.'),
  campaign_closed: tx('The campaign is not running. Start it first.'),
  nobody: tx('Nobody in this audience can be reached on this channel.'),
  too_many: tx('Too many people for one message. Split the audience.'),
};
export const NOTE_LABEL: Record<string, string> = {
  quiet_now: tx('It is quiet time now. The message leaves when the quiet hours are over.'),
  long_sms: tx('This text needs several SMS per person, so it costs more.'),
  account_problem: tx('The last attempt to use this account failed. Check it in the marketing settings.'),
  no_replies: tx('Replies to this message do not reach this system.'),
};

// ---- Settings, accounts and opt-outs ----

export interface MarketingSettings {
  publicUrl: string | null;
  senderName: string | null;
  phoneCountryCode: string | null;
  quietFrom: string;
  quietTo: string;
  emailDailyLimit: number;
  smsDailyLimit: number;
  whatsappDailyLimit: number;
  emailNeedsConsent: boolean;
  smsNeedsConsent: boolean;
  whatsappNeedsConsent: boolean;
  emailFooter: string | null;
  smsFooter: string | null;
  organizationName: string;
  suggestedCountryCode: string | null;
  defaultEmailFooter: string;
  defaultSmsFooter: string;
  channels: Array<{ channel: Channel; provider: string | null; ready: boolean; problem: string | null }>;
}

export type Provider = 'smtp' | 'africastalking' | 'twilio' | 'whatsapp_cloud';

/** The account of a channel; one without an account has only its channel. */
export interface MarketingAccount {
  channel: Channel;
  provider: Provider | null;
  isActive: boolean;
  settings?: Record<string, string>;
  /** Names of the passwords and keys that are stored; never their values. */
  secrets?: string[];
  checkedAt?: string | null;
  problem?: string | null;
  callbackUrl?: string | null;
  verifyToken?: string | null;
  answer?: string;
}

export interface WhatsAppTemplate { name: string; language: string; category: string; body: string; variables: string[] }

export interface Preference {
  id: string;
  channel: Channel;
  address: string;
  status: 'opted_in' | 'opted_out';
  source: string;
  note: string | null;
  partnerId: string | null;
  partnerName: string | null;
  changedAt: string;
  changedByName: string | null;
}
export const PREFERENCE_SOURCE_LABEL: Record<string, string> = {
  link: tx('Opt-out link'), reply: tx('Reply'), form: tx('Website form'), staff: tx('Entered by staff'), provider: tx('Reported by the provider'),
};

export interface Page<T> { data: T[]; meta: { page: number; pageSize: number; total: number; totalPages: number } }

// ---- Reading ----

const clean = (p: Record<string, unknown>) => Object.fromEntries(Object.entries(p).filter(([, v]) => v !== undefined && v !== null && v !== ''));
const get = async <T,>(path: string, params: Record<string, unknown> = {}) => (await api.get<T>(BASE + path, { params: clean(params) })).data;

/*
 * Two families of query keys: `crm-marketing` may be shown offline from this device, `crm-marketing-live` never (what is
 * being sent right now, who opted out, accounts). See lib/offline/cache-policy.ts.
 */

export function useMarketingDashboard(from: string, to: string) {
  return useQuery({
    queryKey: ['crm-marketing', 'dashboard', from, to],
    queryFn: () => get<MarketingDashboard>('/dashboard', { from, to }),
    placeholderData: keepPreviousData,
  });
}

export function useCampaigns(params: { status?: string; type?: string; q?: string } = {}) {
  return useQuery({
    queryKey: ['crm-marketing', 'campaigns', params],
    queryFn: () => get<Campaign[]>('/campaigns', params),
    placeholderData: keepPreviousData,
  });
}

export function useCampaign(id: string | undefined) {
  return useQuery({
    queryKey: ['crm-marketing', 'campaign', id],
    queryFn: () => get<CampaignDetail>(`/campaigns/${id}`),
    enabled: !!id,
  });
}

export function useAudiences() {
  return useQuery({ queryKey: ['crm-marketing', 'audiences'], queryFn: () => get<Audience[]>('/audiences') });
}

export function useAudience(id: string | undefined) {
  return useQuery({ queryKey: ['crm-marketing', 'audience', id], queryFn: () => get<Audience>(`/audiences/${id}`), enabled: !!id });
}

export function useAudienceLookups(enabled = true) {
  return useQuery({
    queryKey: ['crm-marketing', 'audience-lookups'], queryFn: () => get<AudienceLookups>('/audiences/lookups'), enabled, staleTime: 60_000,
  });
}

export function useAudiencePreview(kind: AudienceKind, rules: Rules, enabled = true) {
  return useQuery({
    queryKey: ['crm-marketing-live', 'audience-preview', kind, rules],
    queryFn: async () => (await api.post<AudiencePreview>(`${BASE}/audiences/preview`, { kind, rules })).data,
    enabled,
    placeholderData: keepPreviousData,
    retry: false,
  });
}

export function useMessages(params: Record<string, string | number | undefined>) {
  return useQuery({
    queryKey: ['crm-marketing-live', 'messages', params],
    queryFn: () => get<Page<MarketingMessage>>('/messages', params),
    placeholderData: keepPreviousData,
    staleTime: 0,
    // the counts move while something is being sent
    refetchInterval: (q) => (q.state.data?.data.some((m) => m.status === 'sending') ? 10_000 : false),
  });
}

export function useMessage(id: string | undefined) {
  return useQuery({
    queryKey: ['crm-marketing-live', 'message', id],
    queryFn: () => get<MarketingMessage>(`/messages/${id}`),
    enabled: !!id,
    staleTime: 0,
    // clicks, delivery reports and opt-outs keep coming after the last one has left
    refetchInterval: (q) => (q.state.data?.status === 'sending' ? 5_000 : ['scheduled', 'paused', 'sent'].includes(q.state.data?.status ?? '') ? 30_000 : false),
  });
}

export function useMessageCheck(id: string | undefined, version: string | undefined, enabled = true) {
  return useQuery({
    queryKey: ['crm-marketing-live', 'message-check', id, version],
    queryFn: () => get<MessageCheck>(`/messages/${id}/check`),
    enabled: enabled && !!id,
    placeholderData: keepPreviousData,
    staleTime: 0,
  });
}

/** `counts` are those shown above the list: whenever they move, the list is read again and says the same. */
export function useRecipients(of: 'messages' | 'follow-ups', id: string, params: Record<string, string | number | undefined>, counts: string) {
  return useQuery({
    queryKey: ['crm-marketing-live', 'recipients', of, id, params, counts],
    queryFn: () => get<Page<Recipient>>(`/${of}/${id}/recipients`, params),
    placeholderData: keepPreviousData,
    staleTime: 0,
  });
}

export const countsOf = (c: Counts) => [c.waiting, c.sent, c.delivered, c.failed, c.unknown, c.skipped, c.clicked, c.optedOut].join();

export function useFollowUps() {
  return useQuery({
    queryKey: ['crm-marketing-live', 'follow-ups'], queryFn: () => get<FollowUp[]>('/follow-ups'), staleTime: 0,
    refetchInterval: (q) => (q.state.data?.some((f) => f.isActive) ? 30_000 : false),
  });
}

export function useFollowUpPreview(id: string | undefined, enabled = true) {
  return useQuery({
    queryKey: ['crm-marketing-live', 'follow-up-preview', id],
    queryFn: () => get<FollowUpPreview>(`/follow-ups/${id}/preview`),
    enabled: enabled && !!id,
    staleTime: 0,
  });
}

export function useMarketingSettings() {
  return useQuery({ queryKey: ['crm-marketing-live', 'settings'], queryFn: () => get<MarketingSettings>('/settings'), staleTime: 0 });
}

export function useMarketingAccounts(enabled = true) {
  return useQuery({ queryKey: ['crm-marketing-live', 'accounts'], queryFn: () => get<MarketingAccount[]>('/accounts'), enabled, staleTime: 0 });
}

export function useWhatsAppTemplates(enabled = true) {
  return useQuery({
    queryKey: ['crm-marketing-live', 'templates'], queryFn: () => get<WhatsAppTemplate[]>('/templates'), enabled, staleTime: 60_000, retry: false,
  });
}

export function usePreferences(params: Record<string, string | number | undefined>) {
  return useQuery({
    queryKey: ['crm-marketing-live', 'preferences', params],
    queryFn: () => get<Page<Preference>>('/preferences', params),
    placeholderData: keepPreviousData,
    staleTime: 0,
  });
}

// ---- Writing ----

/** Every marketing screen reads through these two families; a campaign's name also stands in the CRM lists. */
export function useMarketingMutation<TVars, TOut = unknown>(fn: (v: TVars) => Promise<TOut>) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: fn,
    onSuccess: () => Promise.all([
      qc.invalidateQueries({ queryKey: ['crm-marketing'] }),
      qc.invalidateQueries({ queryKey: ['crm-marketing-live'] }),
      qc.invalidateQueries({ queryKey: ['crm-suite', 'lookups'] }),
    ]).then(() => undefined),
  });
}

type Body = Record<string, unknown>;
const send = async <T,>(method: 'post' | 'put' | 'patch' | 'delete', path: string, body?: Body) =>
  (await api.request<T>({ method, url: BASE + path, data: body })).data;

export const marketingApi = {
  saveCampaign: ({ id, ...body }: Body & { id?: string }) => (id ? send<CampaignDetail>('patch', `/campaigns/${id}`, body) : send<CampaignDetail>('post', '/campaigns', body)),
  campaignStatus: ({ id, status }: { id: string; status: CampaignStatus }) => send<CampaignDetail>('post', `/campaigns/${id}/status`, { status }),
  deleteCampaign: (id: string) => send('delete', `/campaigns/${id}`),
  saveCost: ({ campaignId, id, ...body }: Body & { campaignId: string; id?: string }) => (id
    ? send<CampaignDetail>('patch', `/campaigns/${campaignId}/costs/${id}`, body) : send<CampaignDetail>('post', `/campaigns/${campaignId}/costs`, body)),
  deleteCost: ({ campaignId, id }: { campaignId: string; id: string }) => send<CampaignDetail>('delete', `/campaigns/${campaignId}/costs/${id}`),

  saveAudience: ({ id, ...body }: Body & { id?: string }) => (id ? send<Audience>('patch', `/audiences/${id}`, body) : send<Audience>('post', '/audiences', body)),
  deleteAudience: (id: string) => send('delete', `/audiences/${id}`),
  audienceConsent: ({ id, ...body }: { id: string; channel: Channel; note: string }) => send<{ recorded: number }>('post', `/audiences/${id}/consent`, body),

  saveMessage: ({ id, ...body }: Body & { id?: string }) => (id ? send<MarketingMessage>('patch', `/messages/${id}`, body) : send<MarketingMessage>('post', '/messages', body)),
  copyMessage: (id: string) => send<MarketingMessage>('post', `/messages/${id}/copy`),
  deleteMessage: (id: string) => send('delete', `/messages/${id}`),
  testMessage: ({ id, to }: { id: string; to: string }) => send<{ sent: boolean; to: string; reason: string | null }>('post', `/messages/${id}/test`, { to }),
  sendMessage: ({ id, ...body }: { id: string; recipients: number; scheduledAt?: string }) => send<MarketingMessage>('post', `/messages/${id}/send`, body),
  messageAction: ({ id, action, ...body }: { id: string; action: 'pause' | 'resume' | 'cancel'; recipients?: number }) =>
    send<MarketingMessage>('post', `/messages/${id}/${action}`, body),

  saveFollowUp: ({ id, ...body }: Body & { id?: string }) => (id ? send<FollowUp>('patch', `/follow-ups/${id}`, body) : send<FollowUp>('post', '/follow-ups', body)),
  deleteFollowUp: (id: string) => send('delete', `/follow-ups/${id}`),
  testFollowUp: ({ id, to }: { id: string; to: string }) => send<{ sent: boolean; to: string; reason: string | null }>('post', `/follow-ups/${id}/test`, { to }),
  switchFollowUp: ({ id, on }: { id: string; on: boolean }) => send<FollowUp>('post', `/follow-ups/${id}/${on ? 'activate' : 'deactivate'}`),

  saveSettings: (body: Body) => send<MarketingSettings>('put', '/settings', body),
  saveAccount: ({ channel, ...body }: Body & { channel: Channel }) => send<MarketingAccount>('put', `/accounts/${channel}`, body),
  testAccount: (channel: Channel) => send<MarketingAccount>('post', `/accounts/${channel}/test`),
  removeAccount: (channel: Channel) => send('delete', `/accounts/${channel}`),
  savePreference: (body: { channel: Channel; address: string; status: 'opted_in' | 'opted_out'; note?: string }) => send<Preference>('post', '/preferences', body),
};
