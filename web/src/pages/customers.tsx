import { PartnerDetailPage } from '@/pages/partners/PartnerDetailPage';
import { PartnerCreatePage } from '@/pages/partners/PartnerCreatePage';
import { CustomersList } from '@/pages/partners/CustomersList';

export function CustomersPage() {
  return <CustomersList />;
}

export function CustomerDetailPage() {
  return <PartnerDetailPage partnerType="customer" />;
}

export function CustomerCreatePage() {
  return <PartnerCreatePage partnerType="customer" />;
}
