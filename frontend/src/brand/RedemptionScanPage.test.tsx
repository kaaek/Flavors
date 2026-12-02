import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import decode from 'jsqr'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { ApiError, apiFetch } from '../api/client'
import { AuthContext, type AuthContextValue } from '../auth/authContext'
import { RedemptionScanPage } from './RedemptionScanPage'

vi.mock('jsqr', () => ({ default: vi.fn() }))
vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))

const fetchMock = vi.mocked(apiFetch)
const token = 'x'.repeat(43)
const storageKey = 'flavors.redemption.branch.12'
const branches = [
  { id: 1, name: 'Main', location: 'Beirut' },
  { id: 2, name: 'North', location: 'Tripoli' },
]
const confirmed = {
  redemptionId: 52,
  billCents: 10000,
  discountPercent: 25,
  discountCents: 2500,
  finalCents: 7500,
}
const auth: AuthContextValue = {
  state: { status: 'authenticated', me: { id: 12, email: 'cashier@example.com', role: 'BRAND' } },
  refresh: vi.fn(),
  clear: vi.fn(),
}

beforeEach(() => {
  localStorage.clear()
  fetchMock.mockReset().mockResolvedValueOnce(branches)
})

afterEach(() => {
  vi.restoreAllMocks()
  Reflect.deleteProperty(navigator, 'mediaDevices')
})

function open() {
  return render(
    <AuthContext value={auth}>
      <MemoryRouter>
        <RedemptionScanPage />
      </MemoryRouter>
    </AuthContext>,
  )
}

it('validates the stored branch against the live account and remembers a new choice', async () => {
  localStorage.setItem(storageKey, '99')
  const cashier = userEvent.setup()
  const page = open()
  const select = await screen.findByRole('combobox', { name: 'Branch on this device' })
  expect(select).toHaveValue('')
  expect(screen.queryByLabelText('QR token')).not.toBeInTheDocument()
  await cashier.selectOptions(select, '2')
  expect(localStorage.getItem(storageKey)).toBe('2')
  page.unmount()

  fetchMock.mockResolvedValueOnce(branches)
  open()
  expect(await screen.findByRole('combobox')).toHaveValue('2')
  expect(fetchMock).toHaveBeenLastCalledWith('/api/brand/branches')
})

it('only sends a valid confirmed bill once and shows the amount breakdown', async () => {
  localStorage.setItem(storageKey, '1')
  let finish!: (value: typeof confirmed) => void
  fetchMock.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finish = resolve
      }),
  )
  open()
  const cashier = userEvent.setup()
  const qr = await screen.findByLabelText('QR token')
  const bill = screen.getByLabelText('Bill before discount (USD)')
  const submit = screen.getByRole('button', { name: 'Register redemption' })
  await cashier.click(submit)
  expect(screen.getByRole('alert')).toHaveTextContent('valid diner QR code')
  await cashier.type(qr, token)
  await cashier.click(submit)
  expect(screen.getByRole('alert')).toHaveTextContent('at most two decimal places')
  await cashier.type(bill, '100.001')
  await cashier.click(submit)
  expect(screen.getByRole('alert')).toHaveTextContent('at most two decimal places')
  await cashier.clear(bill)
  await cashier.type(bill, '100')
  await cashier.click(submit)
  expect(screen.getByRole('alert')).toHaveTextContent('Confirm that the diner paid')
  expect(fetchMock).toHaveBeenCalledTimes(1)

  await cashier.click(screen.getByRole('checkbox'))
  fireEvent.submit(submit.closest('form')!)
  fireEvent.submit(submit.closest('form')!)
  expect(submit).toBeDisabled()
  expect(fetchMock).toHaveBeenCalledTimes(2)
  expect(fetchMock).toHaveBeenLastCalledWith('/api/brand/redemptions/scan', {
    method: 'POST',
    body: { branchId: 1, qrToken: token, billCents: 10000 },
  })
  finish(confirmed)
  expect(await screen.findByRole('status')).toHaveTextContent('Redemption registered')
  for (const value of ['$100.00', 'Discount (25%)', '$25.00', '$75.00']) {
    expect(screen.getByText(value)).toBeInTheDocument()
  }
  await cashier.click(screen.getByRole('button', { name: 'Scan another code' }))
  expect(screen.getByLabelText('QR token')).toHaveValue('')
  expect(screen.getByRole('checkbox')).not.toBeChecked()
})

it('leaves manual entry available when permission fails and shows the API error', async () => {
  const getUserMedia = vi
    .fn()
    .mockRejectedValue(new DOMException('Permission denied', 'NotAllowedError'))
  Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: { getUserMedia } })
  localStorage.setItem(storageKey, '1')
  fetchMock.mockRejectedValueOnce(
    new ApiError(409, { detail: 'This QR code has already been redeemed.' }),
  )
  open()
  const cashier = userEvent.setup()
  await cashier.click(await screen.findByRole('button', { name: 'Scan with camera' }))
  expect(await screen.findByText(/check camera permissions/i)).toBeInTheDocument()
  await cashier.type(screen.getByLabelText('QR token'), token)
  await cashier.type(screen.getByLabelText('Bill before discount (USD)'), '20.05')
  await cashier.click(screen.getByRole('checkbox'))
  await cashier.click(screen.getByRole('button', { name: 'Register redemption' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('already been redeemed')
  expect(fetchMock).toHaveBeenLastCalledWith('/api/brand/redemptions/scan', {
    method: 'POST',
    body: { branchId: 1, qrToken: token, billCents: 2005 },
  })
})

it('clears a previous scan and reports an invalid camera decode once without sending its contents', async () => {
  const stop = vi.fn()
  const getUserMedia = vi.fn().mockResolvedValue({ getTracks: () => [{ stop }] })
  Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: { getUserMedia } })
  let resumeCamera!: () => void
  vi.spyOn(HTMLMediaElement.prototype, 'play')
    .mockResolvedValueOnce()
    .mockImplementationOnce(
      () =>
        new Promise<void>((resolve) => {
          resumeCamera = resolve
        }),
    )
  vi.spyOn(HTMLMediaElement.prototype, 'readyState', 'get').mockReturnValue(2)
  vi.spyOn(HTMLVideoElement.prototype, 'videoWidth', 'get').mockReturnValue(200)
  vi.spyOn(HTMLVideoElement.prototype, 'videoHeight', 'get').mockReturnValue(200)
  const frame = { data: new Uint8ClampedArray(4), width: 200, height: 200 }
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue({
    drawImage: vi.fn(),
    getImageData: () => frame,
  } as unknown as CanvasRenderingContext2D)
  vi.mocked(decode)
    .mockReturnValueOnce({ data: token } as NonNullable<ReturnType<typeof decode>>)
    .mockReturnValueOnce({ data: 'https://example.test/private?value=secret' } as NonNullable<
      ReturnType<typeof decode>
    >)
  fetchMock.mockResolvedValueOnce(undefined)
  fetchMock.mockRejectedValueOnce(
    new ApiError(400, { detail: 'Scan or enter a valid diner QR code.' }),
  )
  localStorage.setItem(storageKey, '1')
  open()
  await userEvent.click(await screen.findByRole('button', { name: 'Scan with camera' }))
  await waitFor(() => expect(screen.getByLabelText('QR token')).toHaveValue(token))
  expect(decode).toHaveBeenCalledWith(frame.data, 200, 200)
  expect(getUserMedia).toHaveBeenCalledWith({ video: { facingMode: { ideal: 'environment' } } })
  expect(stop).toHaveBeenCalled()
  expect(screen.queryByLabelText('QR camera preview')).not.toBeInTheDocument()
  expect(fetchMock).toHaveBeenLastCalledWith('/api/brand/redemptions/scan/check', {
    method: 'POST',
    body: { branchId: 1, qrToken: token },
  })
  const cashier = userEvent.setup()
  await cashier.type(screen.getByLabelText('Bill before discount (USD)'), '100')
  await cashier.click(screen.getByRole('checkbox'))
  await cashier.click(screen.getByRole('button', { name: 'Scan with camera' }))
  const submit = screen.getByRole('button', { name: 'Register redemption' })
  expect(submit).toBeDisabled()
  expect(screen.getByLabelText('QR token')).toHaveValue('')
  expect(screen.getByRole('checkbox')).not.toBeChecked()
  fireEvent.submit(submit.closest('form')!)
  expect(fetchMock).toHaveBeenCalledTimes(2)
  await waitFor(() => expect(resumeCamera).toBeTypeOf('function'))
  resumeCamera()
  expect(await screen.findByRole('alert')).toHaveTextContent('valid diner QR code')
  expect(fetchMock).toHaveBeenLastCalledWith('/api/brand/redemptions/scan/check', {
    method: 'POST',
    body: { branchId: 1, qrToken: null },
  })
  expect(screen.getByLabelText('QR token')).toHaveValue('')
  expect(screen.getByRole('checkbox')).not.toBeChecked()
  await cashier.click(submit)
  expect(fetchMock).toHaveBeenCalledTimes(3)
})

it('reports an explicitly submitted malformed manual code without a bill or raw QR contents', async () => {
  localStorage.setItem(storageKey, '1')
  fetchMock.mockRejectedValueOnce(
    new ApiError(400, { detail: 'Scan or enter a valid diner QR code.' }),
  )
  open()
  const cashier = userEvent.setup()
  const qr = await screen.findByLabelText('QR token')
  const submit = screen.getByRole('button', { name: 'Register redemption' })
  await cashier.click(submit)
  expect(fetchMock).toHaveBeenCalledTimes(1)
  await cashier.type(qr, 'private unrelated QR contents')
  fireEvent.submit(submit.closest('form')!)
  fireEvent.submit(submit.closest('form')!)
  expect(await screen.findByRole('alert')).toHaveTextContent('valid diner QR code')
  expect(qr).toHaveValue('')
  expect(fetchMock).toHaveBeenCalledTimes(2)
  expect(fetchMock).toHaveBeenLastCalledWith('/api/brand/redemptions/scan/check', {
    method: 'POST',
    body: { branchId: 1, qrToken: null },
  })
})

it('clears a manually entered token when registration reports it unknown', async () => {
  localStorage.setItem(storageKey, '1')
  fetchMock.mockRejectedValueOnce(
    new ApiError(400, { reason: 'INVALID_TOKEN', detail: 'Scan or enter a valid diner QR code.' }),
  )
  open()
  const cashier = userEvent.setup()
  const qr = await screen.findByLabelText('QR token')
  await cashier.type(qr, token)
  await cashier.type(screen.getByLabelText('Bill before discount (USD)'), '100')
  await cashier.click(screen.getByRole('checkbox'))
  const submit = screen.getByRole('button', { name: 'Register redemption' })
  await cashier.click(submit)
  expect(await screen.findByRole('alert')).toHaveTextContent('valid diner QR code')
  expect(qr).toHaveValue('')
  expect(screen.getByRole('checkbox')).not.toBeChecked()
  await cashier.click(submit)
  expect(fetchMock).toHaveBeenCalledTimes(2)
})
