import { test } from '../framework/fixtures.js';

test.describe('Filing Index', () => {
    test('Advanced Search - Document Date', async ({ codexPage }) => {
        await codexPage.navigateToFilingIndex();
        await codexPage.search.companyNameAndNumberInput.enterText('TUSCANY PIZZA LTD');

        // Expand Advanced search section
        await codexPage.search.advancedSearch.detailsToggle.scrollToElement();
        await codexPage.search.advancedSearch.detailsToggle.select();

        // Set the minimum document date
        await codexPage.search.advancedSearch.minDocumentDateYear.scrollToElement();
        await codexPage.search.advancedSearch.minDocumentDateYear.enterText('2023');
        await codexPage.search.advancedSearch.minDocumentDateMonth.enterText('1');
        await codexPage.search.advancedSearch.minDocumentDateDay.enterText('31');

        // Set the maximum document date
        await codexPage.search.advancedSearch.maxDocumentDateYear.enterText('2023');
        await codexPage.search.advancedSearch.maxDocumentDateMonth.enterText('1');
        await codexPage.search.advancedSearch.maxDocumentDateDay.enterText('31');

        await codexPage.search.submitButton.select();

        // Assert search results
        await codexPage.search.assertResultCount(1);
        const result = await codexPage.search.getSearchResult('TUSCANY PIZZA LTD',
            '11162569', '2023-01-31', '2023-06-02');
        await result.filingButton.scrollToElement();
        await result.filingButton.assertVisible();

        // Open Viewer
        await result.viewerButton.scrollToElement();
        const viewerTab = await result.viewerButton.selectPopup();
        await codexPage.assertViewerLoaded(viewerTab);

    });
});
