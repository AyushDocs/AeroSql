package personal.projects.sqlite.entities;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public abstract class Page {
    protected final int pageNumber;
    protected final PageType type;
    protected final byte[] rawData;
}

