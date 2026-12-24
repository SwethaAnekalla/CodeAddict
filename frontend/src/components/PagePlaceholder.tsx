interface PagePlaceholderProps {
  title: string;
  description: string;
}

export function PagePlaceholder({ title, description }: PagePlaceholderProps) {
  return (
    <section className="mx-auto w-full max-w-3xl">
      <h1 className="truncate text-xl font-semibold sm:text-2xl">{title}</h1>
      <p className="mt-2 text-sm text-slate-600">{description}</p>
      <div className="mt-4 rounded border border-dashed border-slate-300 bg-white p-4 text-sm text-slate-500">
        Placeholder page — real content arrives in a later phase.
      </div>
    </section>
  );
}
