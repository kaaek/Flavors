import { useEffect, useState } from 'react'

export function deadlineElapsed(deadline: string | null | undefined) {
  return !!deadline && Date.parse(deadline) <= Date.now()
}

export function useDeadlineElapsed(deadline: string | null | undefined) {
  const [elapsed, setElapsed] = useState<string | null>(() =>
    deadline && deadlineElapsed(deadline) ? deadline : null,
  )
  useEffect(() => {
    if (!deadline) return
    const cutoff = deadline
    let timer: number
    function schedule() {
      const remaining = Date.parse(cutoff) - Date.now()
      timer = window.setTimeout(
        () => {
          if (deadlineElapsed(cutoff)) setElapsed(cutoff)
          else schedule()
        },
        Math.min(Math.max(0, remaining), 2_147_483_647),
      )
    }
    if (!Number.isFinite(Date.parse(deadline))) return
    schedule()
    return () => window.clearTimeout(timer)
  }, [deadline])
  return !!deadline && elapsed === deadline
}
