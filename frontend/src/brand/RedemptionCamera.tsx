import { useEffect, useRef } from 'react'
import { isClaimToken } from '../api/claims'

interface Props {
  onScan: (token: string | null) => void
  onError: (message: string) => void
}

export function RedemptionCamera({ onScan, onError }: Props) {
  const preview = useRef<HTMLVideoElement>(null)

  useEffect(() => {
    const video = preview.current!
    let stopped = false
    let stream: MediaStream | undefined
    let timer: number | undefined
    const stop = () => {
      if (stopped) return
      stopped = true
      window.clearTimeout(timer)
      stream?.getTracks().forEach((track) => track.stop())
      video.srcObject = null
    }

    async function start() {
      if (!navigator.mediaDevices?.getUserMedia) {
        onError('Camera access is unavailable here. Use the QR token field.')
        return
      }

      const { default: decode } = await import('jsqr')
      if (stopped) return
      const media = await navigator.mediaDevices.getUserMedia({
        video: { facingMode: { ideal: 'environment' } },
      })
      if (stopped) {
        media.getTracks().forEach((track) => track.stop())
        return
      }

      stream = media
      video.srcObject = media
      await video.play()
      if (stopped) return

      const canvas = document.createElement('canvas')
      const context = canvas.getContext('2d', { willReadFrequently: true })
      if (!context) throw new Error('Camera image processing unavailable')

      function scanFrame() {
        try {
          if (video.readyState >= 2 && video.videoWidth && video.videoHeight) {
            const scale = Math.min(1, 800 / Math.max(video.videoWidth, video.videoHeight))
            canvas.width = Math.round(video.videoWidth * scale)
            canvas.height = Math.round(video.videoHeight * scale)
            context!.drawImage(video, 0, 0, canvas.width, canvas.height)
            const frame = context!.getImageData(0, 0, canvas.width, canvas.height)
            const token = decode(frame.data, frame.width, frame.height)?.data
            if (token !== undefined) {
              stop()
              onScan(isClaimToken(token) ? token : null)
              return
            }
          }
          timer = window.setTimeout(scanFrame, 150)
        } catch {
          stop()
          onError('Could not read the camera. Use the QR token field.')
        }
      }

      scanFrame()
    }

    void start().catch(() => {
      if (!stopped) {
        stop()
        onError('Could not open the camera. Check camera permissions or use the QR token field.')
      }
    })

    return stop
  }, [onError, onScan])

  return (
    <video
      ref={preview}
      className="redemption-camera"
      aria-label="QR camera preview"
      playsInline
      muted
    />
  )
}
