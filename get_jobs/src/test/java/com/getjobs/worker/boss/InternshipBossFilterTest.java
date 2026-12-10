package com.getjobs.worker.boss;

import com.microsoft.playwright.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.json.JSONObject;
import java.nio.file.Path;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class InternshipBossFilterTest {
    @TempDir Path directory;
    Playwright pw;Browser browser;Page page;
    @BeforeEach void open(){String executable=System.getProperty("internship.test-browser");Assumptions.assumeTrue(executable!=null);
        pw=Playwright.create();browser=pw.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true).setExecutablePath(Path.of(executable)));page=browser.newPage();page.route("**/*",r->r.abort());}
    @AfterEach void close(){if(browser!=null)browser.close();if(pw!=null)pw.close();}
    String field(){return "<div class='condition-filter-select'><div class='current-select' onclick=\"this.nextElementSibling.style.display='block'\">求职类型</div>"
            +"<div class='filter-select-dropdown' style='display:none'><ul><li>全职</li><li onclick=\"this.className='active';this.closest('.condition-filter-select').querySelector('.current-select').textContent='求职类型(1)';this.closest('.filter-select-dropdown').style.display='none'\">实习</li></ul></div></div>";}
    @Test void selectsOnlyVisibleJobTypeDropdownNotAnUnrelatedInternshipLabel(){
        page.setContent("<button onclick=\"window.wrong=true\">实习</button><div style='display:none'>"+field()+"</div>"+field());
        assertTrue(InternshipRunner.internshipFilter(page));assertNull(page.evaluate("window.wrong"));
        assertEquals("active",page.locator(".condition-filter-select").last().locator("li").last().getAttribute("class"));
    }
    @Test void absentOrAmbiguousJobTypeFilterIsReportedUnconfirmed(){
        page.setContent("<p>普通职位列表</p>");assertFalse(InternshipRunner.internshipFilter(page));
        page.setContent(field()+field());assertFalse(InternshipRunner.internshipFilter(page));
    }
    @Test void hoverDrivenMenuIsOpenedWithoutTogglingItsHeader(){
        String html=field().replace("onclick=\"this.nextElementSibling.style.display='block'\"","onclick=\"window.wrongHeaderClick=true\"");
        page.setContent("<style>.condition-filter-select:hover .filter-select-dropdown{display:block!important}</style>"+html);
        assertTrue(InternshipRunner.internshipFilter(page));assertNull(page.evaluate("window.wrongHeaderClick"));
    }
    @Test void nationwideRecommendationDiagnosticOnlyReadsTheWhitelistedPageAndConfirmsSelection(){
        String url="https://www.zhipin.com/web/geek/jobs?city=100010000";
        page.context().route("https://www.zhipin.com/**",r->r.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                .setBody(field()+"<div class='job-card-wrap'>产品实习生</div>")));
        var store=new InternshipStore(directory);var site=new InternshipNativeSites(store,"boss",JSONObject::new);
        Map<?,?> result=(Map<?,?>)site.inspectDetail(page,url);
        assertEquals(url,result.get("url"));assertEquals(true,result.get("internshipFilterConfirmed"));assertEquals(1,result.get("bossCardCount"));assertTrue(store.records().isEmpty());
    }
}
