import { Route, Routes } from 'react-router-dom'
import { CreatorReviewPage } from './admin/CreatorReviewPage'
import { AdminHome } from './admin/AdminHome'
import { AdminUsersPage } from './admin/AdminUsersPage'
import { DisputeListPage } from './admin/DisputeListPage'
import { DisputeReviewPage } from './admin/DisputeReviewPage'
import { ForgotPasswordPage } from './auth/ForgotPasswordPage'
import { LoginPage } from './auth/LoginPage'
import { AdminMfaPage } from './auth/AdminMfaPage'
import { RequireRole } from './auth/RequireRole'
import { ResetPasswordPage } from './auth/ResetPasswordPage'
import type { Role } from './auth/authContext'
import { AdminCampaignPage } from './admin/AdminCampaignPage'
import './auth/authPages.css'
import { BrandAccountPage } from './brand/BrandAccountPage'
import { BrandAnalyticsPage } from './brand/BrandAnalyticsPage'
import { BrandHome } from './brand/BrandHome'
import { CampaignDetailPage } from './brand/CampaignDetailPage'
import { CampaignFormPage } from './brand/CampaignFormPage'
import { CampaignListPage } from './brand/CampaignListPage'
import { CreatorSearchPage } from './brand/CreatorSearchPage'
import { AdminPaymentMonitoringPage } from './admin/AdminPaymentMonitoringPage'
import { CreatorPortfolioPage } from './brand/CreatorPortfolioPage'
import { OfferPage } from './brand/OfferPage'
import { RedemptionScanPage } from './brand/RedemptionScanPage'
import { BrandSearchPage } from './creator/BrandSearchPage'
import { CreatorHome } from './creator/CreatorHome'
import { CreatorAnalyticsPage } from './creator/CreatorAnalyticsPage'
import { CreatorCampaignListPage } from './creator/CreatorCampaignListPage'
import { CreatorCampaignDetailPage } from './creator/CreatorCampaignDetailPage'
import { CreatorStatusPage } from './creator/CreatorStatusPage'
import { PortfolioPage } from './creator/PortfolioPage'
import { SocialAccountsPage } from './creator/SocialAccountsPage'
import { AppShell } from './layout/AppShell'
import './layout/layout.css'
import { LandingPage } from './pages/LandingPage'
import { NotFoundPage } from './pages/NotFoundPage'
import { CreatorStorefrontPage } from './pages/CreatorStorefrontPage'
import { DinerClaimPage } from './pages/DinerClaimPage'
import { StorefrontLinkPage } from './creator/StorefrontLinkPage'
import { RegisterChoicePage } from './pages/RegisterChoicePage'
import { BrandRegistrationPage } from './registration/BrandRegistrationPage'
import { CreatorRegistrationPage } from './registration/CreatorRegistrationPage'
import { CreatorPaymentsPage, CreatorPaymentDetailPage } from './creator/CreatorPaymentsPage'

/** The top bar and frame of one role's area; only that role gets past RequireRole. */
function RoleArea({ role }: { role: Role }) {
  return (
    <RequireRole role={role}>
      <AppShell role={role} />
    </RequireRole>
  )
}

/**
 * Route areas follow the API areas (docs/Architecture.md §10): /creator, /brand and /admin need a role and share
 * that role's top bar (layout/navItems.ts lists its links); the rest is public. A new page = a route here and, if it
 * belongs in the top bar, one line in navItems.ts.
 */
export function AppRoutes() {
  return (
    <Routes>
      <Route path="/" element={<LandingPage />} />
      <Route path="/login" element={<LoginPage />} />
      <Route path="/admin/mfa" element={<AdminMfaPage />} />
      <Route path="/forgot-password" element={<ForgotPasswordPage />} />
      <Route path="/reset-password" element={<ResetPasswordPage />} />
      <Route path="/register" element={<RegisterChoicePage />} />
      <Route path="/register/brand" element={<BrandRegistrationPage />} />
      <Route path="/register/creator" element={<CreatorRegistrationPage />} />
      <Route path="/s/:slug" element={<CreatorStorefrontPage />} />
      <Route path="/claim" element={<DinerClaimPage />} />

      <Route element={<RoleArea role="CREATOR" />}>
        <Route path="/creator" element={<CreatorHome />} />
        <Route path="/creator/analytics" element={<CreatorAnalyticsPage />} />
        <Route path="/creator/brands" element={<BrandSearchPage />} />
        <Route path="/creator/campaigns" element={<CreatorCampaignListPage />} />
        <Route path="/creator/campaigns/:id" element={<CreatorCampaignDetailPage />} />
        <Route path="/creator/portfolio" element={<PortfolioPage />} />
        <Route path="/creator/storefront" element={<StorefrontLinkPage />} />
        <Route path="/creator/social" element={<SocialAccountsPage />} />
        <Route path="/creator/status" element={<CreatorStatusPage />} />
        <Route path="/creator/payments" element={<CreatorPaymentsPage />} />
        <Route path="/creator/payments/:id" element={<CreatorPaymentDetailPage />} />
        <Route path="/creator/*" element={<NotFoundPage />} />
      </Route>

      <Route element={<RoleArea role="BRAND" />}>
        <Route path="/brand" element={<BrandHome />} />
        <Route path="/brand/creators" element={<CreatorSearchPage />} />
        <Route path="/brand/creators/:creatorId/portfolio" element={<CreatorPortfolioPage />} />
        <Route path="/brand/campaigns" element={<CampaignListPage />} />
        <Route path="/brand/campaigns/new" element={<CampaignFormPage />} />
        <Route path="/brand/campaigns/:id" element={<CampaignDetailPage />} />
        <Route path="/brand/campaigns/:id/edit" element={<CampaignFormPage />} />
        <Route path="/brand/campaigns/:id/offer" element={<OfferPage />} />
        <Route path="/brand/redemptions/scan" element={<RedemptionScanPage />} />
        <Route path="/brand/analytics" element={<BrandAnalyticsPage />} />
        <Route path="/brand/account" element={<BrandAccountPage />} />
        <Route path="/brand/*" element={<NotFoundPage />} />
      </Route>

      <Route element={<RoleArea role="ADMIN" />}>
        <Route path="/admin" element={<AdminHome />} />
        <Route path="/admin/users" element={<AdminUsersPage />} />
        <Route path="/admin/creators" element={<CreatorReviewPage />} />
        <Route path="/admin/disputes" element={<DisputeListPage />} />
        <Route path="/admin/disputes/:id" element={<DisputeReviewPage />} />
        <Route path="/admin/campaigns" element={<AdminCampaignPage />} />
        <Route path="/admin/*" element={<NotFoundPage />} />
        <Route path="/admin/payments" element={<AdminPaymentMonitoringPage />} />
      </Route>

      <Route
        path="*"
        element={
          <main className="fl-page">
            <NotFoundPage />
          </main>
        }
      />
    </Routes>
  )
}
