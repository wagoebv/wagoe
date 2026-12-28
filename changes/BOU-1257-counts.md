### Changed

- **Admin list pages may show a total and tab counts of 10,000 or more that are up to 5 seconds old** (BOU-1257).
  With row-level security per user in the database, set `:pagination {:recent-counts? false}`. Otherwise nothing to do.
