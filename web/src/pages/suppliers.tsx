import { SuppliersList } from '@/pages/partners/SuppliersList';
import { PartnerDetailPage } from '@/pages/partners/PartnerDetailPage';
import { PartnerCreatePage } from '@/pages/partners/PartnerCreatePage';

export function SuppliersPage() {
  return <SuppliersList />;
}

export function SupplierDetailPage() {
  return <PartnerDetailPage partnerType="supplier" />;
}

export function SupplierCreatePage() {
  return <PartnerCreatePage partnerType="supplier" />;
}
